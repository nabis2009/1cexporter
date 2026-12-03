package com.onec.log.exporter.spill;

import tools.jackson.databind.json.JsonMapper;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * WAL-like disk spill buffer for event log items.
 *
 * <p>Writes batches of {@link EventLogItem} to JSON Lines files in a configurable directory.
 * Each batch is written to a separate file with atomic write semantics (temp file + rename).
 *
 * <p>Key features:
 * <ul>
 *   <li>One file per batch with naming convention: {@code spill-{timestamp}-{sequence}.jsonl}</li>
 *   <li>Atomic writes using temp file and move to prevent partial files</li>
 *   <li>Thread-safe with {@link ReentrantReadWriteLock}</li>
 *   <li>Configurable max directory size; exceeding the limit causes batches to be dropped</li>
 * </ul>
 *
 * @see SpillReplayService
 * @see FallbackEventLogWriter
 */
public final class DiskSpillWriter implements AutoCloseable {

    static final String SPILL_FILE_GLOB = SpillFileName.SPILL_FILE_GLOB;
    static final String TEMP_FILE_GLOB = SpillFileName.TEMP_FILE_GLOB;

    /**
     * Subdirectory of the buffer holding quarantined batches (ADR-0008).
     *
     * <p>A subdirectory rather than a renamed file in place: every listing of the buffer — replay,
     * sizing, TTL, the sequence seed, the server's health walk — reads the buffer directory itself
     * with a non-recursive glob or regular files only, so a quarantined file drops out of all of
     * them without a single parser learning a new name. It also keeps the name, and with it the
     * timestamp TTL reads the age from.
     */
    public static final String QUARANTINE_DIRECTORY = "quarantine";

    /**
     * Tail a quarantined file's name gets when its move released the cursor of the session that held it
     * (ADR-0008): {@code spill-<millis>-<seq>-released.jsonl}.
     *
     * <p>In the name because it has to outlive the session. Once the saved cursor is past a released
     * batch, its events are no longer re-read from the journal, so the quarantined copy is the only one
     * and its TTL deletion is a loss — in whichever session TTL comes, usually a later one. The mark is
     * set before that, on the move; a session that ends in between leaves its events to be re-read, and
     * the loss may then be counted twice (ADR-0008). A file left by a previous session carries no
     * mark: its events are re-read and spilled again, and charging it would count one loss twice.
     * The parsers a released file can meet go through {@link SpillFileName}, so timestamp, sequence
     * seeding, and {@link #shiftSequence} all understand and preserve the tail uniformly (#121).
     */
    static final String RELEASED_MARKER = SpillFileName.RELEASED_MARKER;

    /**
     * Age past which a {@code .jsonl.tmp} is treated as orphaned and swept.
     *
     * <p>Deliberately a constant and not a setting. It is not a retention policy but an engineering
     * margin — "no single batch write runs longer than this" — and there is no value an operator could
     * usefully turn it to: below the safe margin it destroys live writes, above it only postpones the
     * sweep. Reusing {@code onec.log.spill.ttl-hours} would be worse still: that number says how long
     * <em>undelivered events</em> may be kept, so {@code ttl-hours: 0} ("never throw my events away")
     * would also mean "never throw my rubbish away" — bringing issue #56 back to exactly the busiest
     * installations, the ones that switch TTL off on purpose.
     *
     * <p>A batch write is a serialization plus two fsyncs — seconds at worst — so 24 hours is four to
     * five orders of magnitude of margin. The one thing that could invalidate it is a write path that
     * legitimately takes hours; there is none today, and this constant is what would have to move.
     *
     * <p>The age is read from the file name, whose timestamp is taken when the write starts, and is
     * compared against wall-clock time — the same basis {@link #deleteExpiredEntries} already uses.
     * Both halves being wall-clock leaves one edge: a clock jumping more than 24 hours forward, or a
     * second host sharing the volume whose clock has drifted that far, ages a live temp file past the
     * margin and sweeps it. A monotonic clock cannot help — the timestamp has to survive a process
     * death, which is precisely what monotonic clocks do not do.
     */
    static final long ORPHANED_TEMP_MIN_AGE_MILLIS = TimeUnit.HOURS.toMillis(24);

    /**
     * Minimum spacing between attempts to re-establish the size baseline after the first one failed.
     *
     * <p>A constant and not a setting, for the same reason as the orphan margin above: there is
     * nothing here an operator could usefully tune. It is not a policy but a guard against turning a
     * sick filesystem into one directory walk per batch, and the right value is dictated by how fast
     * a listing failure could plausibly clear, not by the installation.
     *
     * <p>Deliberately not derived from {@code replay-interval-seconds}, which drives the periodic
     * {@link #recalculateSize} from {@code SpillReplayService}. Replay cannot cover the window this
     * retry exists for — from construction to the first replay tick there is no measurement at all,
     * and that window is exactly when a storage outage is spilling hardest. Because the constructor's
     * own attempt does not stamp {@link #lastSizeRetryMillis}, the first write closes that window
     * whatever the replay interval is set to.
     *
     * <p>Past that first window the two do share one clock: any measurement, replay's included,
     * postpones the next write-path retry, so the buffer is measured at most once per interval from
     * all sources combined. With both at 30 seconds the write-path retry then rarely fires — which is
     * the point, since replay has just measured. What the constant guarantees is a floor: raising
     * {@code replay-interval-seconds} does not widen the gap between measurements beyond it.
     *
     * <p>It bounds frequency, not duration. The measurement runs on the write path under the write
     * lock (see {@link #retrySizingIfDue}), so a listing that hangs rather than fails — a wedged NFS
     * mount — stalls writers for as long as it hangs. That exposure is not new: {@code reserve} already
     * calls {@code ensureDirectoryExists} and {@code cleanup} lists the whole directory under the same
     * lock. It is accepted rather than solved, because measuring off the lock would let the batch that
     * triggered the retry be judged against the number the retry just replaced.
     */
    private static final long SIZE_RETRY_MIN_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(30);

    public static boolean isSpillFile(Path path) {
        return SpillFileName.matchesSpillGlob(path);
    }

    /**
     * A temp file of the spill scheme: disk this buffer occupies while holding nothing replay can
     * deliver — either a write in flight, or one orphaned by a process death before publication.
     *
     * <p>Published beside {@link #isSpillFile} so that consumers walking the tree on their own (the
     * server's spill health indicator does, including over directories whose writer is long gone)
     * match the naming scheme through its owner rather than re-spelling it.
     *
     * @param path file to test; only the file name is examined
     * @return true when the name follows {@code spill-*.jsonl.tmp}
     */
    public static boolean isSpillTempFile(Path path) {
        return SpillFileName.matchesTempGlob(path);
    }

    /**
     * Returns {@code fileName} with its sequence number shifted by {@code offset} and the timestamp
     * (and any {@value #RELEASED_MARKER} tag) left intact, or {@code null} when the name does not
     * follow the published spill scheme {@code spill-<millis>-<seq>[-released].jsonl} (#121).
     *
     * <p>Lives here as a thin delegate over {@link SpillFileName} so that all name parsing and
     * formatting stay in one type. Preserving the timestamp is not cosmetic: TTL cleanup reads the
     * age from the name, so a rename that dropped it would reset the file's age.
     *
     * <p>Used by the one-shot adoption of a legacy spill directory (see {@code StorageNameUtils}): a
     * name collision at the target must not leave the file behind, because nothing would ever pick it
     * up again while it still counts towards the reported buffer size.
     *
     * @param fileName spill file name, without directories
     * @param offset   how far to shift the sequence number
     * @return the shifted name, or {@code null} when {@code fileName} cannot be parsed or shifted
     */
    public static @Nullable String shiftSequence(String fileName, long offset) {
        return SpillFileName.parse(fileName)
                .filter(parsed -> !parsed.temp())
                .map(parsed -> {
                    try {
                        return parsed.withSequenceShifted(offset).toFileName();
                    } catch (IllegalArgumentException | ArithmeticException _) {
                        return null;
                    }
                })
                .orElse(null);
    }

    private static final JsonMapper MAPPER = ObjectMapperFactory.createDefault();

    private final Logger logger;
    private final Path spillDirectory;
    /** {@link #QUARANTINE_DIRECTORY} inside {@link #spillDirectory}. */
    private final Path quarantineDirectory;
    private final long maxSizeBytes;
    private final String destination;
    private final @Nullable ExportMetrics metrics;
    private final AtomicLong sequence = new AtomicLong(0);
    private final AtomicReference<SpillCommitListener> commitListener =
            new AtomicReference<>(SpillCommitListener.NOOP);
    private final AtomicLong currentSizeBytes = new AtomicLong(0);
    /**
     * Bytes held by {@code .jsonl.tmp} files as of the last measurement — disk the buffer occupies but
     * does not account anywhere else.
     *
     * <p>Kept strictly out of {@link #currentSizeBytes}, which is a budget and not a report:
     * {@code evictOldestEntries} deletes until that number drops below the cap and can only delete
     * published spill files, so bytes it cannot free would make the loop non-convergent — it would
     * destroy every unreplayed file and still sit above the cap. See ADR-0005.
     */
    private final AtomicLong tempFileBytes = new AtomicLong(0);
    /**
     * Bytes claimed by writes that are serializing but have not landed in the directory yet.
     *
     * <p>Kept separate from {@link #currentSizeBytes} on purpose. Capacity decisions must see it —
     * otherwise N concurrent writers all pass the same check and the "overshoot at most one batch"
     * promise becomes N batches once serialization runs outside the lock. Everything that acts on
     * files must NOT: {@code evictOldestEntries} deletes until {@code currentSizeBytes} drops below
     * the cap, and reserved bytes have no file to delete, so folding them in would send the evictor
     * after real, not-yet-replayed spill files and never converge — destroying data the watermark has
     * already advanced past.
     */
    private final AtomicLong reservedBytes = new AtomicLong(0);
    /**
     * Whether the budget knows where it starts counting from — that is, whether this writer has ever
     * managed to list its own directory.
     *
     * <p>A one-way latch. It says "I do not know what was in the directory before I was born", which
     * is a question asked once and answered once; it is not a claim that {@link #currentSizeBytes} is
     * fresh. After the first successful measurement the counter is maintained incrementally — up on
     * commit, down on replay and eviction — so a later measurement failure leaves a value that is
     * still correct, merely unverified. Letting such a failure re-open the latch would fold those two
     * states into one and make the metric mean "the filesystem hiccuped" instead of "the budget is
     * under-counting".
     *
     * <p>While it is false the {@code max-size-mb} budget is knowingly under-applied: it caps only
     * what this writer wrote itself, so the buffer can overshoot by whatever the directory already
     * held. That is a deliberate choice — see ADR-0006.
     */
    private final AtomicBoolean sizeConfirmed = new AtomicBoolean(false);
    /**
     * Wall clock of the last <em>re</em>-measurement attempt; 0 means one is due now.
     *
     * <p>The constructor's own attempt deliberately does not stamp it: that measurement and the first
     * write are different moments, a transient listing failure may well have cleared in between, and
     * the first write is precisely when the budget starts to matter.
     */
    private final AtomicLong lastSizeRetryMillis = new AtomicLong(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    /**
     * How the buffer measures itself. Production always uses the real directory walk; a test supplies
     * a failing one through the package-private constructor.
     *
     * <p>A seam rather than a real filesystem trick because there is no real trick left. The states
     * this class enters when it cannot list its own directory need the listing to fail <em>while
     * writes keep succeeding</em>, and every honest way to arrange that is unavailable: directory
     * permissions are not enforced for root, which is what the CI Maven job runs as (a test that
     * skips itself there is worse than none — see {@code OpenSearchClientFactoryTest}), and pointing
     * the writer at a non-directory fails the writes too.
     */
    private final DirectorySizer directorySizer;

    /** How the buffer measures its published spill files; see {@link #directorySizer}. */
    @FunctionalInterface
    interface DirectorySizer {
        long measure() throws IOException;
    }

    /**
     * How the buffer opens a directory to list it. Production opens the real one; a test supplies one
     * whose listing breaks halfway through, through the package-private constructor. A seam for the
     * same reason as {@link #directorySizer}: nothing on a real filesystem makes {@code readdir} fail
     * on demand.
     */
    private final DirectoryOpener directoryOpener;
    private final LongSupplier clock;

    /** How the buffer opens a directory for a listing; see {@link #directoryOpener}. */
    @FunctionalInterface
    interface DirectoryOpener {
        DirectoryStream<Path> open(Path directory, String glob) throws IOException;
    }

    /** Which measurement is running, since the two report themselves differently. */
    private enum SizingPass {
        /** The constructor's own first look at the directory. */
        SEEDING,
        /** Any later look: a write-path retry, or the periodic recalculation. */
        REMEASURE
    }

    /**
     * Creates a new disk spill writer.
     *
     * @param spillDirectory directory where spill files are written; created if it does not exist
     * @param maxSizeMb      maximum total size of spill files in megabytes
     * @param destination    storage backend name for metrics tagging
     * @param metrics        export metrics for recording spill events; may be null
     */
    public DiskSpillWriter(Path spillDirectory, long maxSizeMb, String destination,
                           @Nullable ExportMetrics metrics) {
        this(spillDirectory, maxSizeMb, destination, metrics, null);
    }

    /**
     * Creates a new disk spill writer with an optional logger.
     *
     * @param spillDirectory directory where spill files are written; created if it does not exist
     * @param maxSizeMb      maximum total size of spill files in megabytes
     * @param destination    storage backend name for metrics tagging
     * @param metrics        export metrics for recording spill events; may be null
     * @param logger         logger to use; if null, a default logger is created
     */
    public DiskSpillWriter(Path spillDirectory, long maxSizeMb, String destination,
                           @Nullable ExportMetrics metrics, @Nullable Logger logger) {
        this(spillDirectory, maxSizeMb, destination, metrics, logger, null);
    }

    /**
     * Test seam: same as the public constructor, plus a replaceable way of measuring the directory.
     *
     * @param directorySizer measurement to use instead of the real directory walk; null for the real one
     */
    DiskSpillWriter(Path spillDirectory, long maxSizeMb, String destination,
                    @Nullable ExportMetrics metrics, @Nullable Logger logger,
                    @Nullable DirectorySizer directorySizer) {
        this(spillDirectory, maxSizeMb, destination, metrics, logger, directorySizer, null);
    }

    /**
     * Test seam: same as the public constructor, plus replaceable ways of measuring the directory and
     * of opening a directory for a listing.
     *
     * @param directorySizer  measurement to use instead of the real directory walk; null for the real one
     * @param directoryOpener how to open a directory for a listing; null for
     *                        {@link Files#newDirectoryStream(Path, String)}
     */
    DiskSpillWriter(Path spillDirectory, long maxSizeMb, String destination,
                    @Nullable ExportMetrics metrics, @Nullable Logger logger,
                    @Nullable DirectorySizer directorySizer, @Nullable DirectoryOpener directoryOpener) {
        this(spillDirectory, maxSizeMb, destination, metrics, logger, directorySizer, directoryOpener, null);
    }

    DiskSpillWriter(Path spillDirectory, long maxSizeMb, String destination,
                    @Nullable ExportMetrics metrics, @Nullable Logger logger,
                    @Nullable DirectorySizer directorySizer, @Nullable DirectoryOpener directoryOpener,
                    @Nullable LongSupplier clock) {
        this.spillDirectory = Objects.requireNonNull(spillDirectory, "spillDirectory must not be null");
        this.quarantineDirectory = spillDirectory.resolve(QUARANTINE_DIRECTORY);
        if (maxSizeMb <= 0) {
            throw new IllegalArgumentException("maxSizeMb must be > 0");
        }
        this.maxSizeBytes = maxSizeMb * 1024L * 1024L;
        this.destination = Objects.requireNonNull(destination, "destination must not be null");
        this.metrics = metrics;
        this.logger = logger != null ? logger : LoggerFactory.getLogger(DiskSpillWriter.class);
        this.directoryOpener = directoryOpener != null ? directoryOpener : Files::newDirectoryStream;
        this.directorySizer = directorySizer != null ? directorySizer : () -> sumSizes(SPILL_FILE_GLOB);
        this.clock = clock != null ? clock : System::currentTimeMillis;
        initCurrentSize();
    }

    /**
     * Seeds the size budget and the file-name sequence from whatever is already in the directory.
     *
     * <p>Two independent failures, handled independently. Sharing one {@code try} meant that an
     * {@code IOException} from {@link #findMaxSequence()} — raised <em>after</em> the size had been
     * computed successfully — threw that result away.
     *
     * <p>A failure to measure is not fatal here: the writer keeps spilling with the budget counting
     * only its own writes (ADR-0006), reports the state through
     * {@code onec.log.spill.size.unconfirmed}, and retries on the first write.
     */
    private void initCurrentSize() {
        measureAndLatch(SizingPass.SEEDING);
        try {
            this.sequence.set(findMaxSequence());
        } catch (IOException e) {
            logger.warn("Cannot read existing spill file names in {}: {}. New files keep their own "
                    + "timestamp, so they do not collide with what is already there.",
                    spillDirectory, e.getMessage());
        }
        // Observation only — the sweep itself lives in cleanup(). Seeding here just keeps the gauge
        // truthful between construction and the first cleanup pass; a writer is built per exporter
        // session, so that window is short but reported.
        refreshTempFileBytes();
    }

    /**
     * Measures the directory, adopts the result as the budget's starting point and latches
     * {@link #sizeConfirmed}.
     *
     * <p>Callers hold the write lock, except the constructor, which does not need it: {@code this}
     * is unpublished until the constructor returns.
     *
     * @param pass which measurement this is; a {@link SizingPass#REMEASURE} stamps
     *             {@link #lastSizeRetryMillis} and, when it is the one that finally succeeds, reports
     *             how much the budget had been under-counting
     * @return true when the size is confirmed after this call
     */
    private boolean measureAndLatch(SizingPass pass) {
        if (pass == SizingPass.REMEASURE) {
            lastSizeRetryMillis.set(System.currentTimeMillis());
        }
        boolean wasConfirmed = sizeConfirmed.get();
        try {
            long actual = directorySizer.measure();
            long tracked = currentSizeBytes.getAndSet(actual);
            sizeConfirmed.set(true);
            if (pass == SizingPass.SEEDING) {
                return true;
            }
            if (wasConfirmed) {
                if (tracked != actual) {
                    logger.debug("Recalculated spill size for {}: tracked={}, actual={}",
                            destination, tracked, actual);
                }
            } else {
                logger.info("Spill size baseline established for {}: tracked={}, actual={}. Until now "
                        + "the max-size-mb budget under-counted by {} bytes — whatever the directory "
                        + "already held was invisible to it.",
                        destination, tracked, actual, actual - tracked);
            }
            return true;
        } catch (IOException e) {
            if (wasConfirmed) {
                // Not the same state, and not counted as one: the tracked value is maintained
                // incrementally and is still correct, it just could not be verified this time.
                logger.warn("Failed to recalculate spill directory size for {}: {}. The tracked value "
                        + "stays in force — it is unverified, not unknown.", destination, e.getMessage());
            } else {
                if (metrics != null) {
                    metrics.recordSpillSizeUnconfirmed(destination);
                }
                logger.warn("Cannot establish the spill size baseline for {} ({}): {}. Until the first "
                        + "successful measurement the max-size-mb budget counts only what this writer "
                        + "writes itself, so the buffer can overshoot the cap by as much as the "
                        + "directory already held.", destination, spillDirectory, e.getMessage());
            }
            return false;
        }
    }

    /**
     * Re-measures the directory if the baseline is still unknown and the retry interval has elapsed.
     *
     * <p>Called from {@link #reserve}, under the write lock it already holds, so the very batch
     * that triggers the retry is judged against the truth rather than the next one.
     */
    private void retrySizingIfDue() {
        if (sizeConfirmed.get()) {
            return;
        }
        if (System.currentTimeMillis() - lastSizeRetryMillis.get() < SIZE_RETRY_MIN_INTERVAL_MILLIS) {
            return;
        }
        measureAndLatch(SizingPass.REMEASURE);
    }

    /**
     * Republishes {@link #tempFileBytes} from the directory.
     *
     * <p>One method rather than a {@code try} at each call site: a failure to size the temp files means
     * the same thing wherever it happens — the gauge keeps its previous value — and two copies had
     * already drifted to two different log levels for one error.
     */
    private void refreshTempFileBytes() {
        try {
            tempFileBytes.set(measureTempBytes());
        } catch (IOException e) {
            logger.warn("Cannot size the temp files in {}: {}. The gauge keeps its previous value.",
                    spillDirectory, e.getMessage());
        }
    }

    private long findMaxSequence() throws IOException {
        if (!Files.exists(spillDirectory)) {
            return 0L;
        }
        long maxSeq = 0L;
        for (Path path : listDirectory(spillDirectory, SPILL_FILE_GLOB)) {
            long seq = SpillFileName.parse(path).map(SpillFileName::sequence).orElse(0L);
            maxSeq = Math.max(maxSeq, seq);
        }
        return maxSeq;
    }

    /**
     * Writes a batch of event log items to a spill file.
     *
     * <p>Throws {@link SpillBufferFullException} if the buffer is full or the batch
     * would exceed the configured limit. The caller must treat this as a hard drop —
     * neither primary storage nor disk persisted the data.
     *
     * <p>A write after {@link #close()} is rejected rather than accepted-and-ignored, and the same
     * rule applies: the batch reached neither storage nor disk, so the caller owns it as a terminal
     * drop and must account it. This matters because the rejection is unchecked — a caller that
     * only handles the two documented checked exceptions lets it escape, and the batch then goes
     * unaccounted (issue #37).
     *
     * <p><strong>The caller's interrupt does not reach the write</strong> (GitLab #124, #113). The batch is
     * written on a thread of its own, one nobody holds and so nobody interrupts, and the caller waits for
     * it without reacting to an interrupt; the caller's interrupt status is left as it was. The caller is
     * whoever completed the storage's failed future: for the synchronous storages that is the exporter's
     * writer thread, which the exporter's forced shutdown interrupts, for ClickHouse a thread of the
     * storage's executor, which an executor shutdown interrupts. Written on such a thread, the
     * {@link FileChannel} closed itself on the first I/O, and the batch was lost on exactly the stop that
     * caught a write to an unavailable storage; the directory fsync was skipped without a word.
     *
     * <p>The price is that a write stuck on a hung disk holds an interrupted caller just as it holds one
     * that was never interrupted. A stop is still bounded. The decorator's in-flight drain gives up once the
     * decorator's close budget runs out. Whoever waits for the caller gives up at a deadline of its own: the
     * exporter leaves the writer thread behind, and the starter, shutting down the storage executor, stops
     * waiting for a ClickHouse executor thread once the forced timeout has passed.
     *
     * @param items the batch of events to spill; must not be null or empty
     * @return the path of the spill file written, or {@code null} if {@code items} was empty
     * @throws IOException                 if an I/O error occurs during writing
     * @throws SpillBufferFullException    if the buffer is full and items were dropped
     * @throws SpillClosedException        if this writer is already closed
     */
    public Path write(List<EventLogItem> items) throws IOException {
        Objects.requireNonNull(items, "items must not be null");
        if (items.isEmpty()) {
            return null;
        }
        if (closed.get()) {
            throw new SpillClosedException(destination);
        }
        CompletableFuture<Path> written = MdcContextManager.supplyWithMdc(() -> {
            try {
                return writeOnSpillThread(items);
            } catch (IOException e) {
                throw new CompletionException(e);
            }
        }, this::startSpillThread);
        return awaitWritten(written);
    }

    /**
     * Starts a write on a fresh virtual thread. Nothing keeps a reference to it — no executor that could
     * be shut down with {@code shutdownNow()} — so nothing can interrupt it.
     */
    private void startSpillThread(Runnable write) {
        Thread.ofVirtual().name("spill-write-" + destination).start(write);
    }

    /**
     * Waits for the spill thread with {@link CompletableFuture#join()}: it does not react to an interrupt,
     * and an interrupt the caller had, or got while waiting, is still set when it returns. The failure is
     * rethrown as the spill thread raised it, so the caller tells a full buffer from a disk error as before.
     */
    private static Path awaitWritten(CompletableFuture<Path> written) throws IOException {
        try {
            return written.join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    private Path writeOnSpillThread(List<EventLogItem> items) throws IOException {
        // Serialization and both fsyncs run OUTSIDE the lock: they touch a temp file that is unique to
        // this thread (CREATE_NEW on a name taken under the lock), so nothing shared is at risk. Holding
        // the lock across them serialized every spilling thread behind two fsyncs — precisely when the
        // backend is down and the spill path matters most. Only the capacity decision, the name
        // allocation and the directory-visible commit stay under it.
        long reservation = reserve(items.size());
        try {
            SpillWriteResult result = writeAtomically(items, reservation);
            if (result.bytes() == 0) {
                throw bufferFull(items.size(),
                        "Spill batch exceeded the buffer limit once serialized (current "
                                + currentSizeBytes.get() + " bytes, max " + maxSizeBytes
                                + " bytes), dropping " + items.size() + " items for " + destination);
            }

            if (metrics != null) {
                metrics.recordSpilled(destination, items.size());
            }
            logger.debug("Spilled {} items for {}", items.size(), destination);
            return result.file();
        } finally {
            // In a finally, not on the failure path: writeAtomically can throw an IOException from four
            // places (channel open, write, force, move). A reservation leaked on any of them lowers the
            // buffer's usable capacity permanently, which ends as SpillBufferFullException →
            // recordSpillDropped → terminal loss of every later batch. That is a worse failure than the
            // contention this optimisation removes.
            reservedBytes.addAndGet(-reservation);
        }
    }

    /** Records the drop and builds the failure; keeps the three rejection sites in step. */
    private SpillBufferFullException bufferFull(int itemCount, String message) {
        if (metrics != null) {
            metrics.recordSpillBufferFull(destination);
            metrics.recordSpillDropped(destination, itemCount);
        }
        return new SpillBufferFullException(itemCount, message);
    }

    /**
     * Claims capacity for a batch about to be serialized, or fails fast if the buffer is full.
     *
     * <p>Both checks read {@code currentSizeBytes + reservedBytes}: writes that are still serializing
     * have not reached the directory but have already been promised the space.
     *
     * @return the number of bytes reserved; the caller must release them in a {@code finally}
     */
    private long reserve(int itemCount) throws IOException {
        // Rough estimate (1KB/item) so a batch that clearly won't fit is rejected before any disk I/O.
        // Intentionally conservative: a typical EventLogItem serializes to 800-1200+ bytes as JSON, so
        // 1KB reduces false-positive rejections while still catching most overflow cases early.
        long estimatedSize = (long) itemCount * 1024;
        lock.writeLock().lock();
        try {
            ensureDirectoryExists();
            // Before claimed is read, not after: a writer that has just learned the buffer is already
            // over budget has no business waving the batch that taught it through.
            retrySizingIfDue();

            long claimed = currentSizeBytes.get() + reservedBytes.get();
            // Subsumed by the estimate check below (estimatedSize is always >= 1024), and kept anyway:
            // the two answer different operator questions — "the buffer is already full" is a capacity
            // problem, "this batch does not fit" can just be a large batch against a nearly full
            // buffer. Merging them would make the message ambiguous exactly when it is being read.
            if (claimed >= maxSizeBytes) {
                throw bufferFull(itemCount,
                        "Spill buffer full (" + claimed + " bytes >= " + maxSizeBytes
                                + " bytes limit), dropping " + itemCount + " items for " + destination);
            }
            // The estimate has to take part in the decision, not just be reserved. Without it a nearly
            // full buffer accepts every batch here, serializes it in full, fsyncs it, and only then
            // rejects it in the post-write check — burning exactly the I/O this gate exists to skip,
            // during exactly the prolonged-outage scenario the whole optimisation targets.
            if (claimed + estimatedSize > maxSizeBytes) {
                throw bufferFull(itemCount,
                        "Spill batch would exceed buffer limit (claimed " + claimed
                                + " bytes, batch estimate " + estimatedSize + " bytes, max "
                                + maxSizeBytes + " bytes), dropping " + itemCount
                                + " items for " + destination);
            }
            reservedBytes.addAndGet(estimatedSize);
            return estimatedSize;
        } finally {
            lock.writeLock().unlock();
        }
    }


    /**
     * Result of an atomic spill write.
     *
     * @param bytes bytes persisted; 0 means the batch was rejected on overflow
     * @param file  the committed spill file, or null when rejected
     */
    private record SpillWriteResult(long bytes, @Nullable Path file) {}

    /**
     * Lists all spill files in the directory sorted by name (creation order).
     *
     * @return sorted list of spill file paths
     * @throws IOException if an I/O error occurs
     */
    public List<Path> listSpillFiles() throws IOException {
        lock.readLock().lock();
        try {
            if (!Files.exists(spillDirectory)) {
                return List.of();
            }
            return listDirectory(spillDirectory, SPILL_FILE_GLOB).stream().sorted().toList();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Reads event log items from a spill file.
     *
     * @param spillFile the spill file to read
     * @return list of event log items
     * @throws IOException if an I/O error occurs
     */
    public List<EventLogItem> read(Path spillFile) throws IOException {
        Objects.requireNonNull(spillFile, "spillFile must not be null");
        lock.readLock().lock();
        try (Stream<String> lines = Files.lines(spillFile)) {
            return lines
                    .filter(line -> !line.isBlank())
                    .map(this::deserializeItem)
                    .filter(Objects::nonNull)
                    .toList();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Deletes a spill file after successful replay.
     *
     * @param spillFile the file to delete
     * @throws IOException if an I/O error occurs
     */
    public void delete(Path spillFile) throws IOException {
        Objects.requireNonNull(spillFile, "spillFile must not be null");
        lock.writeLock().lock();
        try {
            long size = fileSize(spillFile);
            if (Files.deleteIfExists(spillFile)) {
                currentSizeBytes.updateAndGet(current -> Math.max(0, current - size));
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns the number of pending spill files.
     *
     * @return count of spill files in the directory
     */
    public int getPendingFileCount() {
        try {
            return listSpillFiles().size();
        } catch (IOException _) {
            return 0;
        }
    }

    /**
     * Returns the total size of pending spill files in bytes.
     *
     * <p>Deliberately excludes {@code reservedBytes}: the gauge answers "how much is in the buffer",
     * and reserved bytes have no file yet. Including them would make the gauge disagree with the
     * directory and with what eviction can actually free. The transient under-report lasts only while
     * a batch is being serialized.
     *
     * @return total size in bytes
     */
    public long getPendingBytes() {
        return currentSizeBytes.get();
    }

    /**
     * Re-reads the directory and adopts the result, latching the baseline if it was still unknown.
     *
     * <p>Called periodically by {@code SpillReplayService}, which is what normally closes an
     * unconfirmed baseline within one replay interval.
     */
    public void recalculateSize() {
        lock.writeLock().lock();
        try {
            measureAndLatch(SizingPass.REMEASURE);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Cleans up spill files based on TTL and size eviction, released files included: the same as
     * {@link #cleanup(long, boolean, boolean)} with {@code deleteReleased = true}, so the caller has to
     * charge {@link CleanupResult#releasedEventsLost()} as lost.
     *
     * @param ttlHours   delete files older than this many hours; 0 disables TTL cleanup
     * @param eviction   if true, evict oldest files when directory exceeds maxSizeBytes
     * @return cleanup result with counts, freed bytes and the events of deleted released files
     */
    public CleanupResult cleanup(long ttlHours, boolean eviction) {
        return cleanup(ttlHours, eviction, true);
    }

    /**
     * Cleans up spill files based on TTL and size eviction, optionally sparing released files.
     *
     * <p>A file with {@link #RELEASED_MARKER} — in quarantine, or moved back into the buffer by the
     * operator — is the only copy of its events, so deleting it is a loss the caller has to charge.
     * A caller that cannot charge it right now passes {@code deleteReleased = false}, and such files
     * stay until a pass that can (ADR-0008).
     *
     * <p>A buffer whose listing fails with {@link IOException} still reports what the quarantine's TTL
     * deleted before the listing failed: those files are gone either way, and a released one among them
     * is a loss the caller has to charge all the same (#137). An {@link Error} escaping the buffer
     * listing unwinds without returning that tally (#144).
     *
     * @param ttlHours       delete files older than this many hours; 0 disables TTL cleanup
     * @param eviction       if true, evict oldest files when directory exceeds maxSizeBytes
     * @param deleteReleased whether files with {@link #RELEASED_MARKER} may be deleted in this pass
     * @return cleanup result with counts, freed bytes and the events of deleted released files
     */
    public CleanupResult cleanup(long ttlHours, boolean eviction, boolean deleteReleased) {
        lock.writeLock().lock();
        try {
            if (!Files.exists(spillDirectory)) {
                return CleanupResult.NONE;
            }

            // Before the emptiness check below: a directory holding nothing but orphans has no spill
            // entries at all, and that is precisely the state this sweep exists to drain.
            sweepOrphanedTempFiles();

            // Also before it, for the same reason: a buffer whose every batch is in quarantine has no
            // entries of its own, and its quarantine still has to age out.
            Removed quarantineExpired = deleteExpiredQuarantine(ttlHours, deleteReleased);

            List<SpillFileEntry> entries;
            try {
                entries = listSpillFileEntries();
            } catch (IOException e) {
                logger.warn("Failed to cleanup spill directory for {}: {}", destination, e.getMessage());
                return cleanupResult(quarantineExpired, Removed.NONE);
            }
            if (!deleteReleased) {
                entries.removeIf(entry -> isReleased(entry.path));
            }
            Removed byTtl = quarantineExpired.plus(deleteExpiredEntries(entries, ttlHours));
            Removed byEviction = evictOldestEntries(entries, eviction);
            return cleanupResult(byTtl, byEviction);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Deletes quarantined files older than the TTL.
     *
     * <p>Same TTL and same age as the buffer itself: the name was kept on the way into quarantine,
     * so the age counts from the original spill (ADR-0008).
     *
     * <p>Never throws: a quarantine that cannot be listed must not cost the buffer its own TTL and
     * eviction passes.
     *
     * @return files deleted and the events of those carrying {@link #RELEASED_MARKER}; no bytes,
     *         since quarantine is outside the budget
     */
    private Removed deleteExpiredQuarantine(long ttlHours, boolean deleteReleased) {
        if (ttlHours <= 0 || !Files.isDirectory(quarantineDirectory)) {
            return Removed.NONE;
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(ttlHours);
        Removed removed = Removed.NONE;
        try {
            for (Path path : listDirectory(quarantineDirectory, SPILL_FILE_GLOB)) {
                long ts = extractTimestamp(path);
                boolean released = isReleased(path);
                if (ts <= 0 || ts > cutoff || released && !deleteReleased) {
                    continue;
                }
                removed = removed.plus(deleteQuietly(path, false));
            }
        } catch (IOException e) {
            logger.warn("Failed to list spill quarantine for {}: {}", destination, e.getMessage());
        }
        return removed;
    }

    /**
     * Events a deletion of {@code path} loses: those of a file with {@link #RELEASED_MARKER}, whose
     * move released the cursor past them; 0 for any other file.
     */
    private int eventsLostByDeleting(Path path) {
        return isReleased(path) ? countEvents(path) : 0;
    }

    /** One event per non-blank line, the format {@link #read} parses; 0 when the file cannot be read. */
    private int countEvents(Path path) {
        try (Stream<String> lines = Files.lines(path)) {
            return (int) lines.filter(line -> !line.isBlank()).count();
        } catch (IOException | UncheckedIOException e) {
            logger.warn("Cannot count events of released spill file {}: {}", path, e.getMessage());
            return 0;
        }
    }

    /**
     * Whether a quarantined file's move released the cursor of the session that held it.
     *
     * @param path spill file; only the name is examined
     * @return true when the name ends in {@code -released.jsonl}
     */
    static boolean isReleased(Path path) {
        return SpillFileName.parse(path).map(SpillFileName::released).orElse(false);
    }

    /**
     * Moves a spill file into quarantine and takes it out of the budget (ADR-0008).
     *
     * <p>The file keeps its timestamp and sequence, so the TTL still counts from the original spill. Out of the budget
     * because {@code max-size-mb} caps recoverable data the buffer will deliver by itself
     * (ADR-0005); a quarantined batch is delivered only if the operator brings it back, and left in
     * the budget it would take the space of fresh spills.
     *
     * <p>Refuses to overwrite: names are unique per buffer, so a file of that name already in
     * quarantine means something is wrong, and overwriting it would silently drop a batch. The check
     * is explicit because leaving out {@code REPLACE_EXISTING} is not enough — with
     * {@code ATOMIC_MOVE} the JDK leaves replacement to the platform, and POSIX {@code rename(2)}
     * replaces. The write lock orders it against this buffer's own writers; nothing but an operator
     * working in the same directory at the same instant can slip between the check and the move.
     *
     * <p>A file whose move releases the cursor gets {@link #RELEASED_MARKER} in its name, so that its TTL
     * deletion is charged as a loss in any later session; the rest of the name stays.
     *
     * @param spillFile a published spill file of this buffer
     * @param released  whether the move releases the cursor of the current session
     * @return the file's path in quarantine
     * @throws IOException if the file cannot be moved; it then stays in the buffer
     */
    public Path quarantine(Path spillFile, boolean released) throws IOException {
        Objects.requireNonNull(spillFile, "spillFile must not be null");
        String name = SpillFileName.parse(spillFile)
                .map(parsed -> released ? parsed.asReleased().toFileName() : parsed.toFileName())
                .orElseGet(() -> {
                    String raw = spillFile.getFileName().toString();
                    if (released && raw.endsWith(SpillFileName.SUFFIX)
                            && !raw.endsWith(SpillFileName.RELEASED_MARKER + SpillFileName.SUFFIX)) {
                        return raw.substring(0, raw.length() - SpillFileName.SUFFIX.length())
                                + SpillFileName.RELEASED_MARKER + SpillFileName.SUFFIX;
                    }
                    return raw;
                });
        Path target = quarantineDirectory.resolve(name);
        lock.writeLock().lock();
        try {
            Files.createDirectories(quarantineDirectory);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(target.toString());
            }
            long size = fileSize(spillFile);
            try {
                Files.move(spillFile, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(spillFile, target);
            }
            currentSizeBytes.updateAndGet(current -> Math.max(0, current - size));
        } finally {
            lock.writeLock().unlock();
        }
        // Both entries changed: the file left one directory and appeared in the other. Without the
        // fsyncs a power loss could bring it back into the buffer — harmless, it is retried and
        // quarantined again — or lose it from both, which is not.
        fsyncDirectory(quarantineDirectory);
        fsyncDirectory(spillDirectory);
        return target;
    }

    /**
     * Lists the quarantined files of this buffer, sorted by name.
     *
     * @return quarantined spill files; empty when there is no quarantine
     * @throws IOException if the quarantine exists but cannot be listed
     */
    public List<Path> listQuarantineFiles() throws IOException {
        lock.readLock().lock();
        try {
            if (!Files.isDirectory(quarantineDirectory)) {
                return List.of();
            }
            return listDirectory(quarantineDirectory, SPILL_FILE_GLOB).stream().sorted().toList();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Number of quarantined files, read from the disk on every call — gauge supplier.
     *
     * <p>Counts every file there, previous sessions' included: the gauge answers "how much does
     * the operator have to look at", and a restart's duplicate is still a file to look at.
     *
     * @return quarantined file count; 0 when the quarantine cannot be listed
     */
    public int getQuarantineFileCount() {
        try {
            return listQuarantineFiles().size();
        } catch (IOException _) {
            return 0;
        }
    }

    /**
     * Bytes held by quarantined files, read from the disk on every call — gauge supplier.
     *
     * @return quarantined bytes; 0 when the quarantine cannot be listed
     */
    public long getQuarantineBytes() {
        try {
            long total = 0L;
            for (Path path : listQuarantineFiles()) {
                total += fileSize(path);
            }
            return total;
        } catch (IOException _) {
            return 0L;
        }
    }

    /**
     * Spill files removed by one deletion or a whole pass, the bytes the budget got back, and the
     * events of those among them that carry {@link #RELEASED_MARKER} — lost, since nothing re-reads
     * them from the journal.
     */
    private record Removed(int count, long freedBytes, int releasedEvents) {
        static final Removed NONE = new Removed(0, 0L, 0);

        /** This tally and {@code other} together. */
        Removed plus(Removed other) {
            return new Removed(count + other.count, freedBytes + other.freedBytes,
                    releasedEvents + other.releasedEvents);
        }
    }

    /**
     * The outcome of a pass that deleted {@code byTtl} — the buffer's and the quarantine's — and
     * evicted {@code byEviction}.
     */
    private static CleanupResult cleanupResult(Removed byTtl, Removed byEviction) {
        if (byTtl.count() == 0 && byEviction.count() == 0) {
            return CleanupResult.NONE;
        }
        Removed all = byTtl.plus(byEviction);
        return new CleanupResult(byTtl.count(), byEviction.count(), all.freedBytes(), all.releasedEvents());
    }

    /**
     * Deletes {@code .jsonl.tmp} files older than {@link #ORPHANED_TEMP_MIN_AGE_MILLIS} and republishes
     * {@link #tempFileBytes} from whatever is left.
     *
     * <p><b>Age is the only thing protecting a live write here — not the lock.</b> The caller holds
     * the write lock, but {@link #writeAtomically} serializes and fsyncs its temp file <em>outside</em>
     * that lock on purpose, so a sweep under the lock meets an in-flight temp file exactly as it would
     * without one. Ownership cannot be used instead: the "one directory, one live writer" invariant is
     * breakable both by the unqualified {@code createStorage} overloads, which share one
     * {@code <db>-_none} bucket, and by a second application instance, whose deterministic qualifier
     * resolves to the very same directory. Deleting a foreign in-flight temp file fails its
     * {@code Files.move} and turns the batch into a terminal loss, so the criterion has to be one that
     * never asks whose file it is.
     *
     * <p>Deliberately outside {@link CleanupResult}: that record accounts deleted <em>data</em>, and
     * folding rubbish into it would corrupt the very numbers read when investigating event loss.
     *
     * <p>Never throws: cleanup must not lose its TTL and eviction passes over an unreadable temp file.
     */
    private void sweepOrphanedTempFiles() {
        long cutoff = System.currentTimeMillis() - ORPHANED_TEMP_MIN_AGE_MILLIS;
        int swept = 0;
        long freedBytes = 0L;
        long oldestSweptMillis = Long.MAX_VALUE;
        try {
            for (Path path : listDirectory(spillDirectory, TEMP_FILE_GLOB)) {
                long ts = extractTimestamp(path);
                // ts <= 0 means the name does not carry a timestamp, so its age is unknown and it is
                // left alone: an unknown age is not evidence of being orphaned.
                if (ts <= 0 || ts > cutoff) {
                    continue;
                }
                long size = fileSize(path);
                try {
                    if (Files.deleteIfExists(path)) {
                        swept++;
                        freedBytes += size;
                        oldestSweptMillis = Math.min(oldestSweptMillis, ts);
                    }
                } catch (IOException e) {
                    // warn, not debug: this is the one action that keeps the volume from filling up,
                    // and a file it cannot delete stays forever — nothing retries it differently.
                    logger.warn("Failed to sweep orphaned temp file {}: {}", path, e.getMessage());
                }
            }
        } catch (IOException e) {
            logger.warn("Failed to sweep orphaned temp files in {}: {}", spillDirectory, e.getMessage());
        }
        if (swept > 0) {
            logger.info("Swept {} orphaned spill temp file(s) for {}: {} bytes freed, oldest {} h. "
                    + "Each one is a process death between creating and publishing a spill batch.",
                    swept, destination, freedBytes,
                    TimeUnit.MILLISECONDS.toHours(System.currentTimeMillis() - oldestSweptMillis));
        }
        refreshTempFileBytes();
    }

    /**
     * Total size of the {@code .jsonl.tmp} files present right now.
     *
     * <p>Counts every temp file, not only the ones past the orphan cutoff: the number exists to
     * reconcile {@code du} against {@code onec.log.spill.pending.bytes}, and a live in-flight write
     * occupies the volume just as much as an orphan does. After a sweep pass, what remains is either
     * a live write (transient) or an orphan that could not be deleted.
     */
    private long measureTempBytes() throws IOException {
        return sumSizes(TEMP_FILE_GLOB);
    }

    /**
     * Bytes occupied by {@code spill-*.jsonl.tmp} files — the disk this buffer holds but does not
     * report through {@link #getPendingBytes()}.
     *
     * <p>Seeded at construction and refreshed by every cleanup pass, so between passes it is up to
     * one {@code replay-interval-seconds} stale.
     *
     * <p><b>Counts every temp file, not only orphans.</b> A write in flight is indistinguishable from
     * an orphan by name, and both occupy the volume, so both are reported: the number exists to
     * reconcile {@code du} against {@link #getPendingBytes()}. In-flight files are transient and
     * batch-sized, so a persistently large value does mean orphans — but a single sample does not.
     *
     * <p>Not part of the {@code max-size-mb} budget by design (ADR-0005): these bytes carry no
     * recoverable data, and charging them to a budget whose only consumer is eviction would make
     * eviction destroy real, undelivered batches.
     *
     * @return size in bytes
     */
    public long getTempFileBytes() {
        return tempFileBytes.get();
    }

    /** Deletes (and removes from {@code entries}) files older than the TTL; no-op when ttlHours &le; 0. */
    private Removed deleteExpiredEntries(List<SpillFileEntry> entries, long ttlHours) {
        if (ttlHours <= 0) {
            return Removed.NONE;
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(ttlHours);
        Removed removed = Removed.NONE;
        var it = entries.iterator();
        while (it.hasNext()) {
            SpillFileEntry entry = it.next();
            if (entry.timestamp <= cutoff) {
                removed = removed.plus(deleteQuietly(entry.path, true));
                it.remove();
            }
        }
        return removed;
    }

    /** Evicts oldest-first while the directory exceeds {@code maxSizeBytes}; no-op unless eviction is requested. */
    private Removed evictOldestEntries(List<SpillFileEntry> entries, boolean eviction) {
        if (!eviction || currentSizeBytes.get() <= maxSizeBytes || entries.isEmpty()) {
            return Removed.NONE;
        }
        entries.sort(Comparator.comparingLong(e -> e.timestamp));
        Removed removed = Removed.NONE;
        for (SpillFileEntry entry : entries) {
            if (currentSizeBytes.get() <= maxSizeBytes) {
                break;
            }
            removed = removed.plus(deleteQuietly(entry.path, true));
        }
        return removed;
    }

    private List<SpillFileEntry> listSpillFileEntries() throws IOException {
        List<SpillFileEntry> entries = new ArrayList<>();
        for (Path path : listDirectory(spillDirectory, SPILL_FILE_GLOB)) {
            long ts = extractTimestamp(path);
            if (ts > 0) {
                entries.add(new SpillFileEntry(path, ts));
            }
        }
        return entries;
    }

    static long extractTimestamp(Path path) {
        return SpillFileName.parse(path).map(SpillFileName::timestampMillis).orElse(-1L);
    }

    /**
     * Deletes a spill file, from the buffer or from quarantine, and returns what the deletion removed.
     * A file that is not deleted removes nothing, {@link Removed#NONE}: it is still on disk, and
     * counting it would report the same file again on every pass — for a released file, charge its
     * events as lost on every pass while they are still there.
     *
     * @param inBudget whether the file counts against {@code max-size-mb}: a buffer file does, and its
     *                 bytes go back to the budget; a quarantined file does not, and adds no bytes
     */
    private Removed deleteQuietly(Path path, boolean inBudget) {
        int events = eventsLostByDeleting(path);
        long size = inBudget ? fileSize(path) : 0L;
        try {
            if (Files.deleteIfExists(path)) {
                currentSizeBytes.updateAndGet(current -> Math.max(0, current - size));
                return new Removed(1, size, events);
            }
        } catch (IOException _) {
            logger.debug("Failed to delete spill file during cleanup: {}", path);
        }
        return Removed.NONE;
    }

    private record SpillFileEntry(Path path, long timestamp) {}

    /**
     * Outcome of one {@link #cleanup} pass.
     *
     * @param deletedByTtl         files deleted by TTL, quarantined ones included
     * @param deletedByEviction    files evicted to bring the buffer under {@code max-size-mb}
     * @param freedBytes           bytes the buffer's budget got back; quarantined files are outside
     *                             the budget and add nothing here
     * @param releasedEventsLost   events of deleted files with {@link #RELEASED_MARKER}, in quarantine
     *                             or moved back into the buffer — a loss, since their cursor was
     *                             released (ADR-0008)
     */
    public record CleanupResult(int deletedByTtl, int deletedByEviction, long freedBytes,
                                int releasedEventsLost) {
        // Package-private: the only consumers are this class and tests in the same package.
        // onec-log-exporter ships as an artifact, and un-publishing a constant costs more later
        // than not publishing it now.
        static final CleanupResult NONE = new CleanupResult(0, 0, 0L, 0);

        /** The shape before quarantine existed; kept because the record is published API. */
        public CleanupResult(int deletedByTtl, int deletedByEviction, long freedBytes) {
            this(deletedByTtl, deletedByEviction, freedBytes, 0);
        }

        public boolean hasDeleted() {
            return deletedByTtl > 0 || deletedByEviction > 0;
        }
    }

    /**
     * Attaches the listener notified around spill commits; {@code null} restores the no-op.
     *
     * <p>Bound by {@link FallbackEventLogWriter#attachSpillCoordinator}, and bound <em>before</em> the
     * replay service learns about the same coordinator — the reverse order would leave a window where
     * a file could be committed unclaimed while replay was already reporting deliveries.
     */
    void setCommitListener(@Nullable SpillCommitListener listener) {
        commitListener.set(listener != null ? listener : SpillCommitListener.NOOP);
    }

    @Override
    public void close() {
        closed.set(true);
    }

    /**
     * Serializes the batch to a temp file, then commits it into the directory under the lock.
     *
     * <p>{@code maxSizeBytes} stays a soft limit: a batch of larger-than-1KB items can pass the
     * estimate-based reservation yet push the directory a single batch past the cap. The post-write
     * check below still rejects such a batch. This overshoot is accepted by design — and it is bounded
     * at one batch precisely because {@link #reserve(int)} counts in-flight writes.
     *
     * @param reservation bytes this write reserved; excluded from its own post-write capacity check
     */
    private SpillWriteResult writeAtomically(List<EventLogItem> items, long reservation) throws IOException {
        SpillFileName spillName = SpillFileName.published(clock.getAsLong(), sequence.incrementAndGet());
        Path targetFile = spillDirectory.resolve(spillName.toFileName());
        Path tempFile = spillDirectory.resolve(spillName.asTemp().toFileName());

        // Unlocked: CREATE_NEW on a unique name makes this temp file exclusively ours.
        try (FileChannel channel = FileChannel.open(tempFile,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
             OutputStream os = new BufferedOutputStream(Channels.newOutputStream(channel))) {
            for (EventLogItem item : items) {
                byte[] json = MAPPER.writeValueAsBytes(SpillRecord.from(item));
                os.write(json);
                os.write('\n');
            }
            os.flush();
            // Force data + metadata to disk before atomic rename — protects against
            // data loss on power failure when the OS page cache hasn't flushed yet.
            channel.force(true);
        }

        long tempSize = fileSize(tempFile);

        // Before the write lock, not after: the replay service can only learn about this file through
        // listSpillFiles(), which takes the matching read lock, so notifying here is ordered ahead of
        // any observation of the file. Doing it after the move would leave the very window this
        // notification exists to close.
        SpillCommitListener listener = commitListener.get();
        listener.onSpillCommitting(targetFile);
        boolean published = false;

        lock.writeLock().lock();
        boolean locked = true;
        try {
            // Subtract our own reservation: it is still in reservedBytes, and tempSize is the actual
            // size of that same batch. Adding both would count this write twice and reject batches that
            // fit — which ends as SpillBufferFullException and terminal loss, the more likely the fuller
            // the buffer, i.e. exactly during a prolonged backend outage.
            long othersInFlight = reservedBytes.get() - reservation;
            if (currentSizeBytes.get() + othersInFlight + tempSize > maxSizeBytes) {
                return new SpillWriteResult(0, null);
            }

            // Refuse to overwrite an existing spill file (#92): a name collision means something
            // broke the naming invariant, and replacing the target would silently lose the earlier
            // batch. The explicit check is required because Files.move with ATOMIC_MOVE leaves
            // replacement to the platform, and POSIX rename(2) replaces even without REPLACE_EXISTING.
            if (Files.exists(targetFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(targetFile.toString());
            }

            try {
                Files.move(tempFile, targetFile, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                logger.debug("Atomic move not supported, falling back to regular move");
                Files.move(tempFile, targetFile);
            }
            // Explicit flag rather than inferring the commit from the returned size: bytes()==0 only
            // works as a "rejected" signal because of the Math.max(tempSize, 1) guard below, and
            // deriving control flow from that would break silently if the guard ever went away.
            published = true;
            // Commit the actual size, not the estimate: the reservation is released by the caller, so
            // substituting one for the other here would make the counter drift.
            //
            // fileSize() swallows IOException and returns 0, which here would be actively harmful: the
            // file is already committed to the directory, but bytes()==0 is the caller's "rejected"
            // signal, so the batch would be reported as a terminal loss while SpillReplayService went
            // on to deliver it — double accounting plus a drifting currentSizeBytes. Fall back to the
            // size we know is at least approximately right.
            long committed = fileSize(targetFile);
            if (committed == 0) {
                // tempSize itself comes from fileSize and can be 0 for the same reason, so account at
                // least one byte: zero is the caller's "rejected" signal and the file is already
                // committed. Log the value actually accounted, not the one we tried first.
                committed = Math.max(tempSize, 1);
                logger.warn("Could not stat committed spill file {}, accounting {} bytes instead",
                        targetFile, committed);
            }
            currentSizeBytes.addAndGet(committed);
            lock.writeLock().unlock();
            locked = false;
            // Unlocked: channel.force(true) only made the file's own data+metadata durable; the rename
            // adds/replaces a directory entry that POSIX does not fsync implicitly. Without this the
            // spill file can vanish on power loss after the watermark already advanced past the batch
            // (spill counts as durable) — silent data loss.
            fsyncDirectory();
            return new SpillWriteResult(committed, targetFile);
        } finally {
            if (locked) {
                lock.writeLock().unlock();
            }
            if (!published) {
                listener.onSpillAborted(targetFile);
            }
            // Owned here, not by the caller: writeAtomically can throw from four places, and a caller
            // that never received the path could not clean up after any of them.
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException _) {
                logger.debug("Failed to delete temp file: {}", tempFile);
            }
        }
    }

    /**
     * Best-effort fsync of the spill directory so a rename is durable across power loss.
     *
     * <p>Only the spill (failure) path pays this cost, not the hot write path, so the extra
     * fsync is acceptable for WAL-grade durability. On Linux opening the directory as a
     * {@link FileChannel} and forcing it persists the directory entry. On platforms that do
     * not support opening a directory channel (e.g. Windows) the open throws and we treat it
     * as a no-op — there is no portable JDK API for directory fsync.
     */
    private void fsyncDirectory() {
        fsyncDirectory(spillDirectory);
    }

    private void fsyncDirectory(Path directory) {
        try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) {
            dir.force(true);
        } catch (IOException e) {
            logger.debug("Directory fsync skipped for {}: {}", directory, e.getMessage());
        }
    }

    private @Nullable EventLogItem deserializeItem(String line) {
        try {
            SpillRecord spillRecord = MAPPER.readValue(line, SpillRecord.class);
            return spillRecord.toEventLogItem();
        } catch (Exception e) {
            logger.warn("Failed to deserialize spill line: {}", e.getMessage());
            return null;
        }
    }

    record SpillRecord(
            String fileName,
            long endPosition,
            long lgfEndPosition,
            long id,
            LocalDateTime dateTime,
            TransactionStatus transactionStatus,
            LocalDateTime transactionDateTime,
            long transactionNumber,
            String userUuid,
            String user,
            String computer,
            String application,
            long connection,
            String event,
            Severity severity,
            String comment,
            String metadataUuid,
            String metadata,
            String data,
            String dataPresentation,
            String server,
            int mainPort,
            int addPort,
            long session
    ) {
        static SpillRecord from(EventLogItem item) {
            return new SpillRecord(
                    item.getFileName(),
                    item.getEndPosition(),
                    item.getLgfEndPosition(),
                    item.getId(),
                    item.getDateTime(),
                    item.getTransactionStatus(),
                    item.getTransactionDateTime(),
                    item.getTransactionNumber(),
                    item.getUserUuid(),
                    item.getUser(),
                    item.getComputer(),
                    item.getApplication(),
                    item.getConnection(),
                    item.getEvent(),
                    item.getSeverity(),
                    item.getComment(),
                    item.getMetadataUuid(),
                    item.getMetadata(),
                    item.getData(),
                    item.getDataPresentation(),
                    item.getServer(),
                    item.getMainPort(),
                    item.getAddPort(),
                    item.getSession()
            );
        }

        EventLogItem toEventLogItem() {
            return new EventLogItem(
                    fileName, endPosition, lgfEndPosition, id,
                    dateTime, transactionStatus, transactionDateTime, transactionNumber,
                    userUuid, user, computer, application,
                    connection, event, severity, comment,
                    metadataUuid, metadata, data, dataPresentation,
                    server, mainPort, addPort, session
            );
        }
    }

    private void ensureDirectoryExists() throws IOException {
        if (!Files.exists(spillDirectory)) {
            Files.createDirectories(spillDirectory);
            logger.debug("Created spill directory: {}", spillDirectory);
        }
    }

    /**
     * Total size of the directory entries matching {@code glob}, or 0 when the directory is absent.
     *
     * <p>Lists through {@link #listDirectory}, like every other listing here: the size passes used to
     * walk the same directory a different way, which made two identical questions look like different
     * ones.
     */
    private long sumSizes(String glob) throws IOException {
        if (!Files.exists(spillDirectory)) {
            return 0L;
        }
        long total = 0L;
        for (Path path : listDirectory(spillDirectory, glob)) {
            total += fileSize(path);
        }
        return total;
    }

    /**
     * The entries of {@code directory} matching {@code glob}, in listing order — the one way this class
     * reads a directory.
     *
     * <p>An I/O error in the middle of a listing reaches the caller as the {@link IOException} it is.
     * The iterator of a {@link DirectoryStream} throws it wrapped in the unchecked
     * {@link DirectoryIteratorException}, and every caller here handles {@code IOException} and nothing
     * else: the wrapper used to go straight past all of them — out of a cleanup pass documented never to
     * throw, out of the constructor, and out of the write path's re-measurement, which ADR-0006 promises
     * keeps spilling (#137, ADR-0014). The listing is read to the end before anyone acts on it.
     *
     * @throws IOException if the directory cannot be opened or read to the end
     */
    private List<Path> listDirectory(Path directory, String glob) throws IOException {
        try (DirectoryStream<Path> stream = directoryOpener.open(directory, glob)) {
            List<Path> entries = new ArrayList<>();
            for (Path path : stream) {
                entries.add(path);
            }
            return entries;
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
    }

    private long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException _) {
            return 0L;
        }
    }
}
