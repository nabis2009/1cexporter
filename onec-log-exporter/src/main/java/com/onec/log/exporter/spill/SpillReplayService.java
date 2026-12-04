package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryStrategy;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.Nullable;
import com.onec.log.exporter.MdcContextManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Periodically replays spilled event log batches back to the primary storage.
 *
 * <p>This service checks the spill directory at a configurable interval and replays files in the
 * order of {@link #inReplayOrder}. Files are only deleted after successful replay to the primary
 * writer. If the storage circuit breaker is OPEN, replay is skipped to avoid unnecessary load on an
 * already failing storage backend.
 *
 * <p><b>Quarantine (ADR-0008).</b> A failed replay is <em>counted</em> against its file only if the
 * storage accepted other events since that file's previous failure — a fresh write
 * ({@link #recordAcceptance}) or the replay of another file. That is what tells a hopeless batch
 * from a sick storage: the storage keeps rejecting this batch while taking others. When nothing is
 * accepted, failures pile up uncounted however long it lasts. A file that reaches
 * {@code quarantineAfterFailures} counted failures moves to the buffer's quarantine and releases
 * the cursor it held. A pass stops at its first failure, so it adds at most one failure to the
 * breaker's run; what that costs in quarantine throughput is in ADR-0008.
 *
 * <p>The counts live in memory and start over with each instance, which is one export session.
 * With a healthy storage a hopeless batch does not end the session, so a restart costs at most one
 * more round of counting — see ADR-0008.
 *
 * <p><b>A pass survives its steps (ADR-0014).</b> Replaying the files, cleaning the buffer up and
 * reconciling evictions are caught one by one, so a step that throws costs a line in the log, not the
 * other steps and not the passes after it. An {@code Error} the replay of a file reports is no failure
 * of the file: it is not counted, and the file goes to the back of the queue.
 *
 * @see DiskSpillWriter
 * @see FallbackEventLogWriter
 */
public final class SpillReplayService implements AutoCloseable {

    private final Logger logger;
    private final DiskSpillWriter spillWriter;
    private final EventLogWriter primaryWriter;
    private final Supplier<CircuitBreaker.State> storageStateSupplier;
    private final String destination;
    private final @Nullable ExportMetrics metrics;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService virtualExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean replayInProgress = new AtomicBoolean(false);
    private final Settings settings;
    /**
     * Batches the storage has accepted since this service started, fresh writes and replays
     * alike. Only its movement matters: a failure is counted when it has moved since the file's
     * previous failure.
     */
    private final AtomicLong acceptances = new AtomicLong();
    /** Per-file replay state, for files currently in the buffer; touched by the replay pass only. */
    private final Map<Path, ReplayState> replayStates = new ConcurrentHashMap<>();
    /** Orders arrivals and failures in time, for the replay order; touched by the replay pass only. */
    private long replayClock;
    /**
     * The cause each step last logged in full; touched by the replay pass only. A step failing again
     * for the same cause logs one line, and a step that runs clean forgets it (ADR-0014).
     */
    private final Map<PassStep, LoggedCause> loggedStepFailures = new EnumMap<>(PassStep.class);
    /**
     * The {@code Error} a replay last logged in full; touched by the replay pass only. Forgotten once
     * a file is replayed (ADR-0014).
     */
    private final LoggedCause loggedReplayError = new LoggedCause();
    /**
     * Files already accepted by the storage (or found empty) whose deletion failed. Kept so later
     * passes retry only deletion without re-delivering the batch, and pruned once the file leaves
     * the buffer (#143). Touched by the replay pass only.
     */
    private final Set<Path> pendingDelete = new HashSet<>();
    /**
     * Last post-delivery delete failure logged in full per file; touched by the replay pass only.
     */
    private final Map<Path, LoggedCause> loggedDeleteFailures = new HashMap<>();

    /**
     * Tracks the last cause logged in full as {@link Throwable#toString()} so repeated identical
     * failures collapse to a single WARN line without repeating the stack trace.
     */
    private static final class LoggedCause {
        private @Nullable String last;

        boolean repeats(Throwable failure) {
            String current = failure.toString();
            boolean repeated = current.equals(last);
            last = current;
            return repeated;
        }

        void forget() {
            last = null;
        }
    }
    /**
     * Late-bound watermark coordinator (see {@code docs/design/spill-rpo.md}). Created per export
     * session in {@code EventLogExporter} (after the writer/replay service already exist), so it is
     * attached after construction. {@code null} until attached — replay then advances no watermark
     * (the cursor simply never moves past spilled data, which is still RPO-safe).
     */
    private final AtomicReference<@Nullable SpillWatermarkCoordinator> coordinatorRef = new AtomicReference<>();

    public SpillReplayService(DiskSpillWriter spillWriter,
                              EventLogWriter primaryWriter,
                              Supplier<CircuitBreaker.State> storageStateSupplier,
                              long replayIntervalSec,
                              String destination,
                              @Nullable ExportMetrics metrics) {
        this(spillWriter, primaryWriter, storageStateSupplier, replayIntervalSec, destination, metrics,
                72, true, null);
    }

    public SpillReplayService(DiskSpillWriter spillWriter,
                              EventLogWriter primaryWriter,
                              Supplier<CircuitBreaker.State> storageStateSupplier,
                              long replayIntervalSec,
                              String destination,
                              @Nullable ExportMetrics metrics,
                              @Nullable Logger logger) {
        this(spillWriter, primaryWriter, storageStateSupplier, replayIntervalSec, destination, metrics,
                72, true, logger);
    }

    public SpillReplayService(DiskSpillWriter spillWriter,
                              EventLogWriter primaryWriter,
                              Supplier<CircuitBreaker.State> storageStateSupplier,
                              long replayIntervalSec,
                              String destination,
                              @Nullable ExportMetrics metrics,
                              long ttlHours,
                              boolean evictionEnabled,
                              @Nullable Logger logger) {
        this(spillWriter, primaryWriter, storageStateSupplier, destination, metrics, logger,
                new Settings(replayIntervalSec, ttlHours, evictionEnabled,
                        Settings.DEFAULT_QUARANTINE_AFTER_FAILURES, null, null));
    }

    /**
     * Replay settings of one exporter's buffer.
     *
     * @param replayIntervalSec       seconds between replay passes; must be positive
     * @param ttlHours                age after which files are deleted, quarantined ones included;
     *                                0 disables TTL
     * @param evictionEnabled         whether to evict oldest files over {@code max-size-mb}
     * @param quarantineAfterFailures counted failures that send a file to quarantine; 0 disables
     *                                quarantine (ADR-0008)
     * @param exporterName            exporter (database) name for per-exporter meters; may be null
     * @param storageQualifier        the exporter's storage qualifier for per-exporter meters; may be null
     */
    public record Settings(long replayIntervalSec, long ttlHours, boolean evictionEnabled,
                           int quarantineAfterFailures, @Nullable String exporterName,
                           @Nullable String storageQualifier) {

        /**
         * Default of {@code onec.log.spill.quarantine-after-failures}. The starter's property repeats it
         * as a literal: Spring Boot's configuration metadata reads a default only from a literal, not
         * from a constant of another class.
         */
        public static final int DEFAULT_QUARANTINE_AFTER_FAILURES = 3;

        public Settings {
            if (replayIntervalSec <= 0) {
                throw new IllegalArgumentException("replayIntervalSec must be > 0");
            }
            if (quarantineAfterFailures < 0) {
                throw new IllegalArgumentException("quarantineAfterFailures must be >= 0");
            }
        }
    }

    public SpillReplayService(DiskSpillWriter spillWriter,
                              EventLogWriter primaryWriter,
                              Supplier<CircuitBreaker.State> storageStateSupplier,
                              String destination,
                              @Nullable ExportMetrics metrics,
                              @Nullable Logger logger,
                              Settings settings) {
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        long replayIntervalSec = settings.replayIntervalSec();
        this.spillWriter = Objects.requireNonNull(spillWriter, "spillWriter must not be null");
        this.primaryWriter = Objects.requireNonNull(primaryWriter, "primaryWriter must not be null");
        this.storageStateSupplier = Objects.requireNonNull(storageStateSupplier, "storageStateSupplier must not be null");
        this.destination = Objects.requireNonNull(destination, "destination must not be null");
        this.metrics = metrics;
        this.logger = logger != null ? logger : LoggerFactory.getLogger(SpillReplayService.class);

        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "spill-replay-scheduler-" + destination);
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleWithFixedDelay(
                () -> virtualExecutor.submit(this::replayPending),
                replayIntervalSec, replayIntervalSec, TimeUnit.SECONDS);
    }

    void replayPending() {
        if (closed.get()) {
            return;
        }
        if (!replayInProgress.compareAndSet(false, true)) {
            return;
        }

        MdcContextManager.setPhase("replay");
        MdcContextManager.setStorageType(destination);
        try {
            runStep(PassStep.REPLAY, this::replaySpillFiles);
            runStep(PassStep.CLEANUP, this::runCleanup);
            runStep(PassStep.RECONCILE, this::reconcileEvictedSpills);
        } finally {
            // Whatever happened above: a flag left raised turns every later tick away, and replay
            // stands until the process restarts (#137).
            replayInProgress.set(false);
            MdcContextManager.clearPhase();
            MdcContextManager.clearStorageType();
        }
    }

    /** The steps of a replay pass, in order; each runs whatever the ones before it did. */
    private enum PassStep {
        REPLAY("replay"),
        CLEANUP("cleanup"),
        RECONCILE("eviction reconcile");

        private final String label;

        PassStep(String label) {
            this.label = label;
        }
    }

    /**
     * Runs one step of the pass and keeps whatever it throws inside the pass.
     *
     * <p>Catches everything, {@code Error} included. The pass runs on a thread whose {@code Future}
     * nobody reads, so whatever leaves it is gone without a line, and a cleanup that threw used to
     * leave the pass flag raised as well (#137). Caught here, it is a line in the log, the other steps
     * still run, and the next tick tries again; the session is not failed over it (ADR-0014).
     */
    private void runStep(PassStep step, Runnable action) {
        try {
            action.run();
            loggedStepFailures.remove(step);
        } catch (Throwable failure) { // NOSONAR java:S1181 - uncaught, it vanishes in the Future (ADR-0014)
            logStepFailure(step, failure);
        }
    }

    /**
     * ERROR with the stack trace the first time a cause shows up in a step, one WARN line while it
     * keeps coming back: a step that fails for good fails on every tick, and a stack trace per tick
     * buries the one that says what is wrong.
     */
    private void logStepFailure(PassStep step, Throwable failure) {
        String cause = failure.toString();
        if (loggedStepFailures.computeIfAbsent(step, _ -> new LoggedCause()).repeats(failure)) {
            logger.warn("Spill replay pass for {}: the {} step failed again: {}", destination, step.label, cause);
        } else {
            logger.error("Spill replay pass for {}: the {} step failed: {}. The rest of the pass still ran, and "
                    + "the next pass tries again", destination, step.label, cause, failure);
        }
    }

    /**
     * Replays the files of the buffer, in {@link #inReplayOrder}, until the first that fails. A listing
     * that fails is a line in the log and an empty pass.
     */
    private void replaySpillFiles() {
        try {
            spillWriter.recalculateSize();
            List<Path> spillFiles = spillWriter.listSpillFiles();
            Set<Path> presentFiles = new HashSet<>(spillFiles);
            pendingDelete.retainAll(presentFiles);
            loggedDeleteFailures.keySet().retainAll(presentFiles);
            if (spillFiles.isEmpty()) {
                return;
            }

            List<Path> toReplay = new ArrayList<>(spillFiles.size());
            for (Path spillFile : spillFiles) {
                if (pendingDelete.contains(spillFile)) {
                    retryPendingDelete(spillFile);
                } else {
                    toReplay.add(spillFile);
                }
            }
            if (toReplay.isEmpty()) {
                return;
            }

            if (storageStateSupplier.get() == CircuitBreaker.State.OPEN) {
                logger.debug("Storage circuit breaker is OPEN for {}, skipping spill replay of {} files",
                        destination, toReplay.size());
                return;
            }

            logger.info("Starting spill replay for {}: {} files pending", destination, toReplay.size());

            for (Path spillFile : inReplayOrder(toReplay)) {
                if (closed.get() || storageStateSupplier.get() == CircuitBreaker.State.OPEN) {
                    break;
                }
                if (!replayFile(spillFile)) {
                    // One failure per pass: the breaker counts failures in a row and fresh writes reset
                    // it between passes, so a run of files failing in one pass — new ones included,
                    // which are not yet known to be hopeless — no longer opens it at once (ADR-0008).
                    break;
                }
            }

        } catch (IOException e) {
            logger.warn("Failed to list spill files for {}: {}", destination, e.getMessage());
        }
    }

    /**
     * Attaches the per-session watermark coordinator (see {@code docs/design/spill-rpo.md}). Called by
     * {@code EventLogExporter} once the cursor watermark exists; safe to call with {@code null} to detach.
     */
    public void setSpillWatermarkCoordinator(@Nullable SpillWatermarkCoordinator coordinator) {
        coordinatorRef.set(coordinator);
    }

    /**
     * After replay + cleanup, any still-registered (never-replayed) file that is no longer on disk was
     * evicted (TTL/size) — its data will never reach the storage. Confirm it with its events as lost, which
     * counts them once the cursor moves past it, so a single evicted batch cannot freeze the cursor
     * forever.
     */
    private void reconcileEvictedSpills() {
        SpillWatermarkCoordinator coordinator = coordinatorRef.get();
        if (coordinator == null) {
            return;
        }
        // Ahead of the early return and outside the try: the purge needs no directory listing, and
        // folding it into the listing path would skip it exactly while listing keeps failing — which
        // is when unbound entries pile up.
        coordinator.purgeExpired();
        try {
            // The listing is handed over as a supplier, not taken here: the coordinator has to decide
            // which entries are bound BEFORE the directory is read, or an entry that binds in between
            // gets charged as an eviction while its file is alive. It also skips the listing entirely
            // when nothing is bound, which is what the old pendingCount()==0 early return did.
            coordinator.reconcileEvicted(() -> new HashSet<>(spillWriter.listSpillFiles()));
        } catch (IOException e) {
            logger.debug("Could not list spill files to reconcile evictions for {}: {}",
                    destination, e.getMessage());
        }
    }

    /**
     * Runs unconditionally, even with TTL and eviction both switched off.
     *
     * <p>Neither setting may gate this call. {@code ttl-hours} and {@code eviction-enabled} are
     * retention policy for undelivered <em>events</em>, while {@code cleanup} also sweeps orphaned
     * {@code .tmp} files, which carry no events at all — gating rubbish collection on a data-retention
     * policy leaves the buffer leaking disk in exactly the installations that switch TTL off
     * deliberately (issue #56). Both retention passes inside {@code cleanup} no-op on their own when
     * their setting is off, so with retention fully disabled the call still costs the sweep's two
     * listings plus the spill-file listing that feeds them.
     */
    private void runCleanup() {
        // A released batch's file is the only copy once the cursor is saved past it, so its deletion
        // is a loss, charged through the session's coordinator — events.lost belongs to the
        // exporter. Without one attached, such files are not deleted at all this pass: a count held here
        // would die with this instance if the session never got that far (ADR-0008).
        SpillWatermarkCoordinator coordinator = coordinatorRef.get();
        DiskSpillWriter.CleanupResult result = spillWriter.cleanup(settings.ttlHours(),
                settings.evictionEnabled(), coordinator != null);
        if (result.hasDeleted()) {
            logger.info("Spill cleanup for {}: deletedByTtl={}, deletedByEviction={}, freedBytes={}",
                    destination, result.deletedByTtl(), result.deletedByEviction(), result.freedBytes());
            if (metrics != null) {
                metrics.recordSpillEvicted(destination, result.deletedByTtl(), result.deletedByEviction());
            }
        }
        if (coordinator != null) {
            coordinator.chargeLoss(result.releasedEventsLost());
        }
    }

    /** Returns the settings this service runs with. */
    public Settings getSettings() {
        return settings;
    }

    /**
     * Notes that the storage accepted a fresh write. Called by {@link FallbackEventLogWriter} on every
     * successful primary write; the replay pass counts a failure only if this has moved (ADR-0008).
     */
    public void recordAcceptance() {
        acceptances.incrementAndGet();
    }

    /**
     * Age of the oldest batch holding the cursor back, in seconds; 0 when none — gauge supplier.
     *
     * @return the age in seconds, or 0 without a coordinator or a held batch
     */
    public double oldestHeldAgeSeconds() {
        SpillWatermarkCoordinator coordinator = coordinatorRef.get();
        return coordinator == null ? 0.0 : coordinator.oldestHeldAgeNanos() / 1_000_000_000.0;
    }

    /**
     * Replay state of one file: its failures and its place in the replay order.
     *
     * @param failures             failed replays of this file, counted or not; an {@code Error} is
     *                              none (ADR-0014)
     * @param counted              failures after which the storage had accepted other events
     * @param acceptancesAtLastLook {@link #acceptances} at the file's previous failure, or when the
     *                              pass first saw it
     * @param waitingSince          {@link #replayClock} when the pass first saw the file or, after a
     *                              failure or an {@code Error}, when it last had one: the earlier, the
     *                              sooner it is tried
     */
    private record ReplayState(int failures, int counted, long acceptancesAtLastLook, long waitingSince) {
        ReplayState withWaitingSince(long newWaitingSince) {
            return new ReplayState(failures, counted, acceptancesAtLastLook, newWaitingSince);
        }
    }

    /**
     * Files in the order this pass tries them: the file that has waited longest goes first. A file
     * starts waiting when the pass first sees it, and starts again when it fails or its replay reports
     * an {@code Error}, so new and failed files go last. Since a pass stops at its first failure, that
     * is what keeps any file from standing in front of the others: with the breaker CLOSED each file
     * waits at most as many passes as there are files before it, and files arriving later do not add
     * to that; a pass cut short by the breaker — found OPEN, or not letting the call through — moves no
     * one. A file that succeeds leaves the buffer, and the pass goes on.
     *
     * <p>The order is the same in HALF_OPEN: the probe call goes to the file that has waited longest,
     * whatever its counts. Skipping files with counted failures there would leave the breaker in OPEN
     * for good on an idle exporter — it leaves OPEN only on a call, and nothing else makes one — and
     * putting them last would hand every probe to a hopeless file whose failures were never counted.
     * The price is that a hopeless file whose turn has come may take the probe and send the breaker
     * back to OPEN for one more wait (ADR-0008).
     *
     * <p>Also forgets the state of files no longer in the buffer and starts one for new files.
     */
    private List<Path> inReplayOrder(List<Path> spillFiles) {
        replayStates.keySet().retainAll(new HashSet<>(spillFiles));
        long now = acceptances.get();
        for (Path spillFile : spillFiles) {
            // A new file's baseline is the moment the pass first sees it: acceptances before that tell
            // nothing about this batch. The listing is oldest first, so new files join in age order.
            replayStates.computeIfAbsent(spillFile, _ -> new ReplayState(0, 0, now, ++replayClock));
        }
        List<Path> ordered = new ArrayList<>(spillFiles);
        ordered.sort(Comparator.comparingLong(file -> replayStates.get(file).waitingSince()));
        return ordered;
    }

    /**
     * @return whether the file was delivered (or empty) so the pass may continue — false on a read or
     *         write failure, quarantine included, on an {@code Error}, and when the breaker did not let
     *         the call through
     */
    private boolean replayFile(Path spillFile) {
        long startNanos = System.nanoTime();
        List<EventLogItem> items = null;
        try {
            items = spillWriter.read(spillFile);
            if (items.isEmpty()) {
                replayStates.remove(spillFile);
                deleteDelivered(spillFile);
                return true;
            }

            primaryWriter.writeEventLogDataAsync(items).get();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            logger.warn("Spill replay interrupted for {}", destination);
            return false;
        } catch (Exception | Error e) { // NOSONAR java:S1181 - uncaught Error heads the queue for good (ADR-0014)
            Error reported = RetryStrategy.reportedError(e);
            if (reported != null) {
                onReplayError(spillFile, reported);
                return false;
            }
            if (ExceptionUtils.findCause(e, CircuitBreakerOpenException.class) != null) {
                // The storage never saw the batch, so this is no failure of the file: it keeps its
                // place and nothing is counted, as when the pass finds the breaker OPEN (ADR-0008).
                logger.debug("Circuit breaker did not let the replay of {} through for {}",
                        spillFile.getFileName(), destination);
                return false;
            }
            onReplayFailure(spillFile, items, e);
            return false;
        }

        // The storage accepted the batch: post-delivery failures must never count against the file,
        // send it to quarantine, or cause it to be replayed again on the next pass (#143).
        replayStates.remove(spillFile);
        acceptances.incrementAndGet();
        loggedReplayError.forget();

        deleteDelivered(spillFile);

        // Confirm the batch's dispatch sequence so the durable cursor may now advance past it
        // (it was held back while the data was only on the local spill disk). No-op if no
        // coordinator is attached or the file is left over from a previous process.
        SpillWatermarkCoordinator coordinator = coordinatorRef.get();
        if (coordinator != null) {
            try {
                coordinator.onReplayed(spillFile);
            } catch (Exception | Error e) { // NOSONAR java:S1181 - batch is already delivered (#143)
                logger.error("Failed to confirm watermark after replaying spill file {} for {}: {}",
                        spillFile.getFileName(), destination, e.toString(), e);
            }
        }

        if (metrics != null) {
            try {
                metrics.recordSpillReplayed(destination, items.size());
                long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                metrics.recordSpillReplayDuration(destination, durationMs);
            } catch (Exception | Error e) { // NOSONAR java:S1181 - batch is already delivered (#143)
                logger.error("Failed to record metrics after replaying spill file {} for {}: {}",
                        spillFile.getFileName(), destination, e.toString(), e);
            }
        }
        logger.debug("Replayed {} items from {} for {}", items.size(), spillFile.getFileName(), destination);
        return true;
    }

    private void deleteDelivered(Path spillFile) {
        try {
            spillWriter.delete(spillFile);
            pendingDelete.remove(spillFile);
            loggedDeleteFailures.remove(spillFile);
        } catch (Exception | Error e) { // NOSONAR java:S1181 - batch is already delivered (#143)
            pendingDelete.add(spillFile);
            logDeleteFailure(spillFile, e);
        }
    }

    private void retryPendingDelete(Path spillFile) {
        try {
            spillWriter.delete(spillFile);
            pendingDelete.remove(spillFile);
            loggedDeleteFailures.remove(spillFile);
            logger.debug("Deleted previously replayed spill file {} for {}", spillFile.getFileName(), destination);
        } catch (Exception | Error e) { // NOSONAR java:S1181 - deletion retries on the next pass (#143)
            logDeleteFailure(spillFile, e);
        }
    }

    private void logDeleteFailure(Path spillFile, Throwable failure) {
        String cause = failure.toString();
        if (loggedDeleteFailures.computeIfAbsent(spillFile, _ -> new LoggedCause()).repeats(failure)) {
            logger.warn("Could not delete already replayed spill file {} for {} again: {}",
                    spillFile.getFileName(), destination, cause);
        } else {
            logger.error("Could not delete already replayed spill file {} for {}: {}. The batch will not be "
                    + "replayed again, and deletion will be retried on the next pass",
                    spillFile.getFileName(), destination, cause, failure);
        }
    }

    private void countReplayFailure() {
        if (metrics != null) {
            metrics.recordSpillReplayFailure(destination, settings.exporterName(), settings.storageQualifier());
        }
    }

    /**
     * Takes an {@code Error} the replay of a file reported — thrown by the call or by reading the file,
     * or the cause of the failed future — as no failure of the file (ADR-0014).
     *
     * <p>It says nothing about the batch: a broken JVM or broken code fails every batch alike. So it is
     * not counted and never sends the file to quarantine, which would release the cursor over a batch
     * that may be fine. The file goes to the back of the queue, as after a failure: left at the head,
     * it would stop every pass, since a pass stops at its first failure (ADR-0008), and the files
     * behind it would never be replayed.
     *
     * <p>Logged like a failing step of the pass: ERROR with the stack trace the first time a cause shows
     * up, one WARN line while it keeps coming back, in full again once a file has been replayed.
     */
    private void onReplayError(Path spillFile, Error error) {
        countReplayFailure();
        replayStates.computeIfPresent(spillFile, (_, previous) -> previous.withWaitingSince(++replayClock));
        String cause = error.toString();
        if (loggedReplayError.repeats(error)) {
            logger.warn("Spill file {} for {} could not be replayed again: {}",
                    spillFile.getFileName(), destination, cause);
        } else {
            logger.error("Spill file {} for {} could not be replayed: {}. An Error is not counted against the "
                    + "file and never sends it to quarantine (ADR-0014): the file goes to the back of the "
                    + "queue and stays in the buffer", spillFile.getFileName(), destination, cause, error);
        }
    }

    /**
     * Counts the failure if the storage accepted other events since the file's previous one, and sends
     * the file to quarantine once the count reaches the threshold (ADR-0008).
     *
     * <p>Logs WARN on a file's first failure and on its quarantine, DEBUG in between: a hopeless file
     * fails every tick, and a line per tick per file drowns the one line that says what to do.
     */
    private void onReplayFailure(Path spillFile, @Nullable List<EventLogItem> items, Throwable e) {
        countReplayFailure();
        long now = acceptances.get();
        ReplayState previous = replayStates.getOrDefault(spillFile, new ReplayState(0, 0, now, 0L));
        boolean counts = now > previous.acceptancesAtLastLook();
        ReplayState current = new ReplayState(previous.failures() + 1,
                previous.counted() + (counts ? 1 : 0), now, ++replayClock);
        replayStates.put(spillFile, current);

        int threshold = settings.quarantineAfterFailures();
        if (counts && threshold > 0 && current.counted() >= threshold) {
            quarantine(spillFile, items, current, e);
            return;
        }
        if (current.failures() == 1) {
            logger.warn("Failed to replay spill file {} for {}: {}",
                    spillFile.getFileName(), destination, e.getMessage());
        } else {
            logger.debug("Failed to replay spill file {} for {} again ({} failures, {} counted): {}",
                    spillFile.getFileName(), destination, current.failures(), current.counted(),
                    e.getMessage());
        }
    }

    private void quarantine(Path spillFile, @Nullable List<EventLogItem> items, ReplayState state,
                            Throwable cause) {
        SpillWatermarkCoordinator coordinator = coordinatorRef.get();
        boolean released = coordinator != null && coordinator.holds(spillFile);
        Path quarantined;
        try {
            quarantined = spillWriter.quarantine(spillFile, released);
        } catch (IOException io) {
            // Stays in the buffer, still counted: the next counted failure tries again.
            logger.warn("Could not quarantine spill file {} for {}: {}. It stays in the buffer and "
                    + "keeps holding the cursor", spillFile.getFileName(), destination, io.getMessage());
            return;
        }
        replayStates.remove(spillFile);
        int events = released ? coordinator.onQuarantined(spillFile, items == null ? 0 : items.size()) : 0;
        if (metrics != null) {
            metrics.recordSpillQuarantined(destination, settings.exporterName(), settings.storageQualifier(),
                    events);
        }
        logger.warn("Quarantined spill file {} for {}: the storage rejected it {} times while accepting "
                        + "other events, so the batch itself is most likely what it refuses. {} The batch "
                        + "stays in {} until ttl-hours. Last error: {}. To retry it, move the file back into "
                        + "{} — see docs/RUNBOOKS.md, OnecLogSpillQuarantined",
                spillFile.getFileName(), destination, state.counted(),
                released ? "The cursor it held is released." : "It held no cursor of this session.",
                quarantined.getParent(), cause.getMessage(), spillFile.getParent());
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        scheduler.shutdown();
        virtualExecutor.shutdown();
        try {
            if (!scheduler.awaitTermination(10, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
            if (!virtualExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                virtualExecutor.shutdownNow();
            }
        } catch (InterruptedException _) {
            scheduler.shutdownNow();
            virtualExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        logger.debug("SpillReplayService shut down for {}", destination);
    }
}
