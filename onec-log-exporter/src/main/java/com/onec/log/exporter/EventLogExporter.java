package com.onec.log.exporter;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.WorkAdmission;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOwner;
import com.onec.log.exporter.cursor.CursorWatermarkPersister;
import com.onec.log.exporter.cursor.CursorWatermarkTracker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.exporter.retry.RetryStrategy;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpilledToBufferException;
import com.onec.log.exporter.spill.SpillWatermarkCoordinator;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Orchestrates the export of 1C Event Logs to a destination storage.
 * <p>
 * This class implements a producer-consumer pattern where the main thread reads
 * events from the source (Producer) and a pool of worker threads writes them
 * to the storage (Consumers).
 * <p>
 * Key responsibilities:
 * <ul>
 *     <li>Validating configuration settings.</li>
 *     <li>Initializing the log reader and storage.</li>
 *     <li>Managing the lifecycle of writer threads.</li>
 *     <li>Buffering events in a blocking queue.</li>
 *     <li>Handling graceful shutdown and cancellation.</li>
 * </ul>
 */
public class EventLogExporter implements AutoCloseable {

    /** Upper bound on how long a consumer holds the dispatch lock while waiting for an item. */
    private static final long CLAIM_POLL_SLICE_MS = 250L;

    /** Bound on a single cursor watermark save attempt. */
    private static final Duration WATERMARK_SAVE_TIMEOUT = Duration.ofSeconds(30);
    /** Backoff before re-trying a failed watermark save (woken early by a newer watermark). */
    private static final Duration WATERMARK_RETRY_DELAY = Duration.ofSeconds(5);
    /** Minimum interval between WARN logs for repeated watermark save failures. */
    private static final Duration WATERMARK_WARN_INTERVAL = Duration.ofSeconds(30);

    private final EventLogExporterSettings settings;
    private final EventLogWriter writer;
    private final EventLogPositionReader positionReader;
    private final @Nullable EventLogPositionWriter positionWriter;
    private final EventLogReaderFactory readerFactory;
    private final Logger logger;
    private final ExportMetrics metrics;
    private final @Nullable ExportContext exportContext;
    /** Configured zone used to convert event {@code LocalDateTime} to an instant for lag metrics. */
    private final ZoneId zoneId;

    private final String destination;
    private final @Nullable String exporterName;
    /**
     * Stable per-exporter discriminator from {@link ExportContext}. Tells this exporter apart from a
     * namesake serving the same information base into another storage, so decommissioning one does
     * not take the other's meters with it (issue #62). Null when the context carries none.
     */
    private final @Nullable String storageQualifier;
    /**
     * This session's hold on the exporter's circuit breaker meters (ADR-0011); null without metrics or
     * when the storage has no breaker. Released in {@link #close()}, after the writer is closed, so the
     * calls the writer makes while closing are counted too — unless closing outlives the close budget:
     * then it is released once the budget runs out, and the calls the interrupted writer still makes
     * are not counted.
     */
    private final ExportMetrics.@Nullable CircuitBreakerBinding circuitBreakerBinding;
    private final ExecutorService writerExecutor;
    private final BlockingQueue<EventLogItem> queue;
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private final AtomicReference<String> currentLgpFile = new AtomicReference<>();
    private final AtomicReference<EventLogReader> eventLogReader = new AtomicReference<>();

    /**
     * Optional pipeline tracing via Micrometer Observation (task 8.2.1). Defaults to {@link
     * ObservationRegistry#NOOP} (zero overhead) until a registry is injected. Per-batch write observations
     * use an explicit {@link #sessionObservation} parent so the trace context survives the producer→virtual
     * writer-thread handoff without relying on thread-local propagation.
     */
    private final AtomicReference<ObservationRegistry> observationRegistry = new AtomicReference<>(ObservationRegistry.NOOP);
    /** Per-session parent observation; {@code null} until {@link #doStart} starts it. */
    private final AtomicReference<Observation> sessionObservation = new AtomicReference<>();
    /** Admission control for active (backlog-draining) work; UNLIMITED unless the manager injects a throttle. */
    private final AtomicReference<WorkAdmission> workAdmission = new AtomicReference<>(WorkAdmission.UNLIMITED);
    private static final Runnable NO_ACTION = () -> { };
    /** Run once the session reaches work; see {@link #setOnReachedWork}. */
    private final AtomicReference<Runnable> onReachedWork = new AtomicReference<>(NO_ACTION);
    /**
     * What this session fails with, or {@code null} while nothing has broken: the exception
     * {@link #start} throws, worded for the part that broke and carrying its cause. Set once, by the
     * first part that breaks outside shutdown: a writer thread that leaves its loop (see
     * {@link #writerStopped}), or the cursor persister's worker (see {@link #persisterDied}). The
     * producer stops on it, and {@link #doStart} throws it once the pipeline is closed. Neither
     * recovers on its own. With no writer left the queue fills, the producer blocks holding its
     * work-admission slot, and the session would stay alive doing nothing (ADR-0013); with no persister
     * the session would write on while the cursor stays put, and every event since would be re-read
     * after a restart (ADR-0015).
     */
    private final AtomicReference<EventLogExporterException> sessionFailure = new AtomicReference<>();
    /**
     * The caller's cancellation token, set by {@link #doStart} before the writers start. A stop begins
     * when the caller raises it, not when the pipeline gets round to shutting the writers down: a writer
     * or the persister that breaks in between breaks during the stop (see {@link #stopping}).
     */
    private final AtomicReference<AtomicBoolean> callerToken = new AtomicReference<>(new AtomicBoolean());

    /**
     * Serializes batch <em>claiming</em> (poll + drain + sequence assignment) so that the
     * dispatch sequence order matches source {@code id} order. Writes still run concurrently.
     */
    private final ReentrantLock dispatchLock = new ReentrantLock();
    private final AtomicLong dispatchSeq = new AtomicLong();
    /** Gap-free cursor tracker; created in {@link #initializeReader()} before any batch is enqueued. */
    private final AtomicReference<CursorWatermarkTracker> watermarkTracker = new AtomicReference<>();
    /** Single-flight async persister for advanced watermarks; created alongside the tracker. */
    private final AtomicReference<CursorWatermarkPersister> watermarkPersister = new AtomicReference<>();
    /**
     * Holds back the watermark for batches that were spilled to disk (not yet durable in storage) and
     * advances it when they are replayed. Created per session only when the writer supports spill
     * (see {@code docs/design/spill-rpo.md}); {@code null} otherwise.
     */
    private final AtomicReference<SpillWatermarkCoordinator> spillCoordinator = new AtomicReference<>();

    /** Sentinel for {@link #forcedDrainDeadlineNanos}: the shutdown has not been forced (yet). */
    private static final long NOT_FORCED = Long.MIN_VALUE;
    /**
     * Wall-clock deadline (in {@link System#nanoTime()} terms) for the forced drain, or
     * {@link #NOT_FORCED}. Set once, before {@code shutdownNow()}, by {@link #beginForcedShutdown()}.
     *
     * <p>Forced mode is tracked explicitly rather than through the thread's interrupt flag: the flag
     * is consumed by whichever blocking call observes it first, so a drain thread that entered the
     * loop after its interrupt was spent would see {@code isInterrupted() == false} and run the full
     * retry schedule — which is exactly what made {@code shutdownForceTimeoutSec} toothless.
     */
    private final AtomicLong forcedDrainDeadlineNanos = new AtomicLong(NOT_FORCED);

    /**
     * Fraction of {@code shutdownForceTimeoutSec} the drain loop may spend, leaving the remainder for
     * the writer threads to unwind before {@code awaitTermination} gives up on them.
     */
    private static final double FORCED_DRAIN_BUDGET_RATIO = 0.8;

    /**
     * Outcome of a single batch write, distinguishing spill (hold cursor) from loss (advance cursor).
     *
     * <h2>Ownership contract</h2>
     *
     * <p>The outcome of a batch is owned by this class alone, and only it may increment
     * {@code onec.log.events.lost}, {@code onec.log.events.discarded} and
     * {@code onec.log.events.spilled.exported}. It sees the batch through its retry layer and knows
     * whether the data reached storage, reached the spill disk, or reached neither — and it alone
     * knows whether the cursor moves past the batch, which is what makes a batch that reached neither
     * lost rather than re-read (ADR-0012). {@code FallbackEventLogWriter} reports a batch that
     * neither the primary write nor the disk spill took by failing the write, and counts nothing;
     * {@code LostAccountingOwnershipTest} enforces both halves.
     *
     * <p>A storage must <strong>never</strong> account its own failure. Doing so is wrong twice
     * over: with the spill buffer on, whatever exception it raises spills the batch, which is later
     * replayed (no loss at all — yet {@code events.lost} would grow in exactly the RPO-safe
     * configuration the spill buffer exists for), and the exporter counts the same batch again once
     * its own retries are exhausted. {@code ClickHouseStorage}, {@code AbstractBulkStorage} (ES/OS),
     * {@code LogstashStorage} and {@code AbstractHttpStorage} (Loki/Alloy/VictoriaLogs) all follow
     * this rule.
     *
     * <p>Consequence for the accounting unit: a storage that internally splits a batch (by target
     * index, for instance) and fails partway still yields one exporter-level outcome for the whole
     * batch. Duplicates on replay are expected under the at-least-once contract.
     *
     * <h2>The outcomes</h2>
     * <ul>
     *   <li>{@code WRITTEN} — durable in storage. Advance the watermark.</li>
     *   <li>{@code SPILLED} — on the local spill disk only. Hold the watermark until replay.</li>
     *   <li>{@code LOST} — neither the storage nor the spill buffer took it. Advance the watermark with
     *       the batch's events as lost: no replay will ever confirm it. They are counted in
     *       {@code events.lost} once the watermark reaches the durable cursor, and as discarded
     *       ({@code cursor_held}) if the session ends before it does — see
     *       {@link #confirmWatermark}. The name is where such a batch usually ends, not a verdict.</li>
     *   <li>{@code ABANDONED} — the forced-shutdown deadline expired, or an interrupt ended the wait,
     *       while the write was still in flight; or the write left no outcome at all, because it threw
     *       past the retry layer — an {@code Error}, thrown or reported, or a failure escaping it — and
     *       the session ends on that (ADR-0013). Never confirmed, so the cursor stays before the batch
     *       and the next session re-reads it; accounted once, when abandoned, as discarded
     *       ({@code in_flight}) — or as lost when the cursor does not persist. Whatever the write does
     *       later is nobody's to count, so without a persisted cursor {@code lost} can be an overcount:
     *       the write may still deliver the batch, or the spill decorator spill it for the next session
     *       to replay. An overcount is the safer error for a loss counter (ADR-0012). See
     *       {@code WriterTask#abandon}.</li>
     * </ul>
     */
    private enum WriteOutcome { WRITTEN, SPILLED, LOST, ABANDONED }

    /** Result of {@link WriterTask#writeBatch}: the outcome and, for {@code SPILLED}, the spill file. */
    private record WriteResult(WriteOutcome outcome, @Nullable Path spillFile) {}

    public EventLogExporter(EventLogExporterSettings settings,
                            EventLogWriter writer,
                            EventLogReader eventLogReader,
                            Logger logger) {
        this(settings, writer, writer instanceof EventLogPositionReader reader ? reader : null,
             (s, p) -> eventLogReader, logger, null);
    }

    public EventLogExporter(EventLogExporterSettings settings,
                            EventLogWriter writer,
                            EventLogPositionReader positionReader,
                            EventLogReaderFactory readerFactory,
                            Logger logger) {
        this(settings, writer, positionReader, readerFactory, logger, null);
    }

    public EventLogExporter(EventLogExporterSettings settings,
                            EventLogWriter writer,
                            EventLogPositionReader positionReader,
                            EventLogReaderFactory readerFactory,
                            Logger logger,
                            ExportMetrics metrics) {
        this(settings, writer, positionReader, readerFactory, logger, metrics, null);
    }

    public EventLogExporter(EventLogExporterSettings settings,
                            EventLogWriter writer,
                            EventLogPositionReader positionReader,
                            EventLogReaderFactory readerFactory,
                            Logger logger,
                            ExportMetrics metrics,
                            @Nullable ExportContext exportContext) {
        this.settings = Objects.requireNonNull(settings, "Settings must not be null");
        this.writer = Objects.requireNonNull(writer, "Writer must not be null");
        this.positionReader = positionReader;
        this.positionWriter = writer instanceof EventLogPositionWriter pw ? pw : null;
        this.readerFactory = Objects.requireNonNull(readerFactory, "ReaderFactory must not be null");
        this.logger = Objects.requireNonNull(logger, "Logger must not be null");
        this.metrics = metrics;
        this.exportContext = exportContext;
        // Never null in production (settings default to systemDefault); guard for partially-stubbed settings.
        this.zoneId = settings.getTimeZone() != null ? settings.getTimeZone() : ZoneId.systemDefault();
        this.destination = StorageDestinationResolver.resolve(writer);
        this.exporterName = exportContext != null ? exportContext.databaseName() : null;
        this.storageQualifier = exportContext != null ? exportContext.storageQualifier() : null;

        if (metrics != null) {
            if (exporterName != null) {
                metrics.initializeForExporter(destination, exporterName, storageQualifier);
            } else {
                metrics.initializeForDestination(destination);
            }
        }

        validateSettings();

        int queueCapacity = settings.getPortion() * settings.getCollectedFactor();
        this.queue = new ArrayBlockingQueue<>(queueCapacity);
        this.writerExecutor = Executors.newVirtualThreadPerTaskExecutor();

        // Last, once nothing above can throw: a binding taken by a constructor that then failed would
        // never be released.
        CircuitBreaker breaker = storageCircuitBreaker(writer);
        this.circuitBreakerBinding = metrics != null && breaker != null
                ? metrics.bindCircuitBreaker(destination, exporterName, storageQualifier, breaker)
                : null;
    }

    /**
     * The circuit breaker of the storage behind {@code writer}, past the spill decorator; null when the
     * storage has none.
     */
    private static @Nullable CircuitBreaker storageCircuitBreaker(EventLogWriter writer) {
        EventLogWriter storage = writer instanceof FallbackEventLogWriter fallback
                ? fallback.getPrimaryWriter() : writer;
        return storage instanceof CircuitBreakerOwner owner ? owner.getCircuitBreaker() : null;
    }

    /**
     * Sets the Micrometer {@link ObservationRegistry} for pipeline tracing (task 8.2.1). {@code null} resets
     * to {@link ObservationRegistry#NOOP} (no tracing, no overhead). Call before {@link #start}.
     */
    public void setObservationRegistry(@Nullable ObservationRegistry registry) {
        this.observationRegistry.set(registry != null ? registry : ObservationRegistry.NOOP);
    }

    /**
     * Sets the admission control for active work. {@code null} resets to {@link WorkAdmission#UNLIMITED}
     * (no throttling). Call before {@link #start}. The manager injects a per-path throttle so that
     * {@code max-concurrent-exporters} bounds concurrently-draining paths rather than live sessions.
     */
    public void setWorkAdmission(@Nullable WorkAdmission admission) {
        this.workAdmission.set(admission != null ? admission : WorkAdmission.UNLIMITED);
    }

    /**
     * Sets the action run once the session reaches work: the resume position has been read and the
     * journal is open on it. From that point the session only reads the journal and writes to
     * storage, and a write the storage does not accept is handled inside the session — by retry or
     * by the spill buffer — instead of ending it. {@code null} resets to no action. Call before
     * {@link #start}.
     *
     * <p>Runs once per {@link #start}, on the calling thread and inside the session's MDC context,
     * before the first event is read. It is not run when the session fails earlier, which is the
     * point: a storage that connects lazily (Elasticsearch, OpenSearch) is first contacted by the
     * cursor read, so an unreachable node fails the session here and not while the storage is being
     * created. The exporters manager ends an exporter failure in this action (GitLab #110).
     *
     * @param action the action, or {@code null} for none
     */
    public void setOnReachedWork(@Nullable Runnable action) {
        this.onReachedWork.set(action != null ? action : NO_ACTION);
    }

    private void validateSettings() {
        String logFolder = settings.getLogFolder();
        if (logFolder == null || logFolder.isBlank()) {
            throw new InvalidExportConfigurationException("Event log folder is not specified");
        }
        if (!new File(logFolder).exists()) {
            throw new InvalidExportConfigurationException("Event log folder does not exist: " + logFolder);
        }
        if (settings.getWritingMaxDop() <= 0) {
            throw new InvalidExportConfigurationException("WritingMaxDegreeOfParallelism must be > 0");
        }
        if (settings.getCollectedFactor() <= 0) {
            throw new InvalidExportConfigurationException("CollectedFactor must be > 0");
        }
        if (settings.getPortion() <= 0) {
            throw new InvalidExportConfigurationException("Portion must be > 0");
        }
        if (settings.getReadingTimeout() <= 0) {
            throw new InvalidExportConfigurationException("ReadingTimeout must be > 0");
        }
    }

    /**
     * Starts the export process.
     * <p>
     * This method blocks until the process is cancelled or completed (in archive mode).
     *
     * @param cancellationToken Token to signal cancellation of the process.
     * @throws EventLogExporterException if a critical error occurs during initialization or processing,
     *                                   or the session's writing or its cursor persister broke
     *                                   (ADR-0013, ADR-0015).
     * @throws InterruptedException      if the thread is interrupted while waiting.
     */
    public void start(AtomicBoolean cancellationToken) throws EventLogExporterException, InterruptedException {
        if (exportContext != null) {
            var thrown = new AtomicReference<Exception>();
            MdcContextManager.runWithContext(exportContext, () -> {
                try {
                    doStart(cancellationToken);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    thrown.set(e);
                } catch (Exception e) {
                    thrown.set(e);
                }
            });
            if (thrown.get() instanceof EventLogExporterException e) {
                throw e;
            } else if (thrown.get() instanceof InterruptedException e) {
                throw e;
            } else if (thrown.get() != null) {
                throw new EventLogExporterException("Unexpected error during export", thrown.get());
            }
        } else {
            doStart(cancellationToken);
        }
    }

    private void doStart(AtomicBoolean cancellationToken) throws EventLogExporterException, InterruptedException {
        logStartupInfo();
        callerToken.set(cancellationToken);

        int threads = settings.getWritingMaxDop();
        for (int i = 0; i < threads; i++) {
            writerExecutor.submit(new WriterTask());
        }

        if (metrics != null && exportContext != null) {
            metrics.registerQueueGauge(
                    exportContext.databaseName(),
                    exportContext.storageQualifier(),
                    queue::size,
                    () -> queue.size() + queue.remainingCapacity()
            );
            // Read through the reference on scrape: the tracker is created later, in initializeReader.
            metrics.registerCursorPendingGauge(destination, exportContext.databaseName(),
                    exportContext.storageQualifier(), () -> {
                        CursorWatermarkTracker tracker = watermarkTracker.get();
                        return tracker == null ? 0 : tracker.pendingCount();
                    });
        }

        this.sessionObservation.set(Observation.createNotStarted("onec.log.export.session", observationRegistry.get())
                .lowCardinalityKeyValue("destination", destination)
                .start());
        try {
            initializeReader();
            onReachedWork.get().run();
            processEventLoop(cancellationToken);
        } finally {
            shutdownPipeline();
            Observation session = sessionObservation.get();
            if (session != null) {
                session.stop();
            }
        }
        throwIfSessionFailed();
    }

    /**
     * Fails a session that something broke. The manager records it as the exporter's failure and tries
     * again after the retry pause, and the next session resumes from the persisted cursor — the batch
     * a writer died on included: it was never confirmed (ADR-0013). After the persister's death that
     * cursor is older still: it stays where the last save left it (ADR-0015).
     */
    private void throwIfSessionFailed() throws EventLogExporterException {
        EventLogExporterException failure = sessionFailure.get();
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * Records what this session fails with, unless something broke first: the first failure is the one
     * reported.
     *
     * <p>The message names the cause's class because {@code StackOverflowError} and its kin carry no
     * message of their own, and the reason shown for the exporter then comes from this wrapper.
     *
     * @param what  what broke, as the start of the message ("Writing to …")
     * @param cause what broke it
     * @return {@code true} if this call recorded the session failure; {@code false} if an earlier
     *         failure had already claimed it
     */
    private boolean failSession(String what, Throwable cause) {
        return sessionFailure.compareAndSet(null, new EventLogExporterException(
                what + " broke on " + cause.getClass().getSimpleName() + "; the session fails", cause));
    }

    private void logStartupInfo() {
        logger.info("Log folder: {}", settings.getLogFolder());
        if (settings.isLoadArchive()) {
            logger.warn("\"Load archive\" mode enabled");
        }
        logger.info("Portion per request: {}", settings.getPortion());
    }

    private void initializeReader() throws InterruptedException {
        EventLogPosition position = resolveStartPosition();

        // Initialize the gap-free cursor watermark before the producer enqueues anything,
        // so every dispatched batch (seq 0..N) is tracked. No batch can be claimed earlier
        // because the producer loop runs only after this method returns.
        this.watermarkTracker.set(new CursorWatermarkTracker(position));
        // Warn on the effective behaviour, not on the declared interface: the spill decorator
        // implements EventLogPositionWriter unconditionally and drops saves on the floor when the
        // primary writer does not, so with spill enabled this warning used to never fire.
        if (!cursorIsPersisted()) {
            logger.warn("Writer {} does not support explicit cursor persistence "
                    + "(EventLogPositionWriter); resume position will not advance.", destination);
        }
        if (positionWriter != null) {
            this.watermarkPersister.set(new CursorWatermarkPersister(positionWriter, destination,
                    WATERMARK_SAVE_TIMEOUT, WATERMARK_RETRY_DELAY, WATERMARK_WARN_INTERVAL, logger, metrics,
                    this::persisterDied));
        }

        // RPO-safe spill: when the writer buffers to disk, hold the cursor back for spilled batches
        // and advance it only when they are replayed (or, on eviction, confirmed with their events as
        // lost). The coordinator bridges the replay service to this session's watermark. See
        // docs/design/spill-rpo.md.
        if (writer instanceof FallbackEventLogWriter fallback) {
            SpillWatermarkCoordinator coordinator =
                    new SpillWatermarkCoordinator(this::confirmWatermark, this::recordLostItems);
            this.spillCoordinator.set(coordinator);
            fallback.attachSpillCoordinator(coordinator);
        }

        this.eventLogReader.set(createReaderWithRotationFallback(position));
    }

    /**
     * Reads the resume position for live mode, or returns {@code null} to start from the beginning
     * (archive mode, no position reader, or no persisted cursor).
     */
    private EventLogPosition resolveStartPosition() throws InterruptedException {
        if (settings.isLoadArchive() || positionReader == null) {
            logger.warn("LoadArchive=true, live mode disabled");
            return null;
        }
        long timeoutSec = settings.getReadingTimeout();
        EventLogPosition position;
        try {
            position = positionReader.readEventLogPositionAsync()
                    .get(timeoutSec, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            // Fail-fast on startup rather than silently resuming from zero.
            throw new ExportConnectionException("Failed to read event log position", e);
        } catch (TimeoutException e) {
            throw new ExportConnectionException(
                    "Timed out after " + timeoutSec + "s reading event log position", e);
        }
        if (position != null) {
            logger.info("File {} will be read from {}",
                    position.getFileName(), position.getEndPosition());
        } else {
            logger.info("No previous position found. Starting from beginning.");
        }
        return position;
    }

    /**
     * Creates the reader for the given position, retrying from the beginning when the cursor's
     * .lgp file has been rotated away by 1C (otherwise propagates the failure).
     */
    private EventLogReader createReaderWithRotationFallback(EventLogPosition position) {
        try {
            return Objects.requireNonNull(
                    readerFactory.createReader(settings, position),
                    "ReaderFactory returned null reader");
        } catch (LogFileNotFoundException e) {
            if (position == null || !isCursorFileMissing(e, position)) {
                throw e;
            }
            logger.warn("Cursor file '{}' no longer exists (likely rotated by 1C). Resetting position to start from beginning.",
                    position.getFileName());
            return Objects.requireNonNull(
                    readerFactory.createReader(settings, null),
                    "ReaderFactory returned null reader");
        }
    }

    /**
     * Whether the missing file is the cursor's {@code .lgp}, the one 1C may have rotated away. Any other missing
     * file, the {@code .lgf} above all, is no rotation: resetting the cursor would export the log again from its
     * start, and the session fails instead (#153). An exception that names no file — thrown by a third-party
     * reader factory, say — counts as the cursor's, as it did before.
     */
    private static boolean isCursorFileMissing(LogFileNotFoundException e, EventLogPosition position) {
        Path missing = e.getMissingFile();
        if (missing == null) {
            return true;
        }
        Path name = missing.getFileName();
        return name != null && name.toString().equals(position.getFileName());
    }

    /**
     * Holds the admission state across the read loop. A work-admission slot is acquired only when
     * there is an item to process (busy) and released as soon as the reader catches up to the tail
     * (idle), so {@code max-concurrent-exporters} throttles active draining rather than live sessions.
     */
    private static final class AdmissionState {
        boolean held;
        long sinceNanos;
    }

    private void processEventLoop(AtomicBoolean cancellationToken) throws InterruptedException {
        // A failed session stops the producer as the caller's cancellation does: after broken writing,
        // reading on would only fill a queue nobody drains, and the full queue would hold the
        // work-admission slot forever; after the persister's death it would only add to what the next
        // session re-reads. The caller's token itself is left alone — the manager reads it as "restart
        // with the new configuration", without the retry pause and without recording a failure
        // (ADR-0013).
        CancellationToken stop = () -> cancellationToken.get() || sessionFailure.get() != null;
        AdmissionState admission = new AdmissionState();

        try {
            while (!stop.isCancellationRequested()) {
                if (!processSingleEvent(stop, admission)) {
                    return; // stopped while waiting for a work-admission slot
                }
            }
        } finally {
            releaseAdmission(admission);
        }
    }

    /**
     * @param stop the caller's cancellation or broken writing
     * @return {@code false} if a stop was observed while waiting for an admission slot
     *         (the loop must stop); {@code true} otherwise.
     */
    private boolean processSingleEvent(CancellationToken stop, AdmissionState admission)
            throws InterruptedException {
        EventLogItem item = null;
        boolean timedOut = false;

        long startNanos = System.nanoTime();
        try {
            item = eventLogReader.get().readNextEventLogItem(stop);
        } catch (EventLogReaderTimeoutException _) {
            timedOut = true;
        }

        if (item != null) {
            if (!ensureAdmitted(admission, stop)) {
                return false;
            }
            dispatchReadItem(item, startNanos, stop);
            return true;
        }

        // No item: caught up to the live tail (timeout) or reached archive EOF. Release the slot so
        // another path can drain its backlog, then pause. (item == null without a timeout in live
        // mode means cancellation — the loop's while-condition will exit and finally releases.)
        boolean caughtUp = timedOut || settings.isLoadArchive();
        if (caughtUp) {
            releaseAdmission(admission);
            pauseIfIdle();
        }
        return true;
    }

    /**
     * Ensures a work-admission slot is held before processing an item: acquires one on an
     * idle&rarr;busy transition, and — under sustained backlog — periodically yields and re-acquires
     * (busy-lease) so waiting paths get a fair turn. The already-read item is kept by the caller and
     * dispatched only after this returns, so blocking here never drops it.
     *
     * @return {@code true} if a slot is held; {@code false} if cancelled while waiting.
     */
    private boolean ensureAdmitted(AdmissionState admission, CancellationToken token) throws InterruptedException {
        long busyLeaseMs = settings.getBusyLeaseMs();
        if (!admission.held) {
            if (!workAdmission.get().acquire(token)) {
                return false;
            }
            admission.held = true;
            admission.sinceNanos = System.nanoTime();
        } else if (busyLeaseMs > 0
                && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - admission.sinceNanos) > busyLeaseMs) {
            workAdmission.get().release();
            admission.held = false;
            if (!workAdmission.get().acquire(token)) {
                return false;
            }
            admission.held = true;
            admission.sinceNanos = System.nanoTime();
        }
        return true;
    }

    private void releaseAdmission(AdmissionState admission) {
        if (admission.held) {
            workAdmission.get().release();
            admission.held = false;
        }
    }

    /** Records read metrics and enqueues a successfully read item, honouring in-flight cancellation. */
    private void dispatchReadItem(EventLogItem item, long startNanos, CancellationToken stop)
            throws InterruptedException {
        recordReadMetric(startNanos);
        if (metrics != null) {
            metrics.recordIngestLag(destination, lagFrom(item.getDateTime()));
        }
        if (stop.isCancellationRequested()) {
            // Cancellation in flight: try to hand the already-read event to the queue so
            // the consumers' drain phase can still write it. If the queue cannot accept it
            // (full while shutting down) it was never dispatched, so it is a discard.
            if (!queue.offer(item)) {
                recordUnconfirmed(1, ExportMetrics.DISCARD_REASON_QUEUE_FULL_ON_CANCEL);
            }
        } else if (!queue.offer(item)) {
            if (metrics != null && exporterName != null) {
                metrics.recordQueueBlocked(exporterName, storageQualifier);
            }
            enqueueBlocking(item, stop);
        }
        checkFileChange();
    }

    private void enqueueBlocking(EventLogItem item, CancellationToken stop) throws InterruptedException {
        long pollMs = Math.max(50L, settings.getIdlePauseMs());
        while (!stop.isCancellationRequested()) {
            if (queue.offer(item, pollMs, TimeUnit.MILLISECONDS)) {
                return;
            }
        }
        // Cancelled while waiting: never dispatched, so the watermark never passed it.
        recordUnconfirmed(1, ExportMetrics.DISCARD_REASON_QUEUE_FULL_ON_CANCEL);
    }

    private void recordReadMetric(long startNanos) {
        String lgpFile = currentLgpFile.get();
        if (metrics != null && lgpFile != null) {
            long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            metrics.recordRead(lgpFile, 1, durationMs);
        }
    }

    private void checkFileChange() {
        String newFile = eventLogReader.get().getLgpFileName();
        if (newFile != null) {
            String previousFile = currentLgpFile.getAndUpdate(current ->
                    newFile.equals(current) ? current : newFile
            );
            if (!newFile.equals(previousFile)) {
                MdcContextManager.updateLgpFile(newFile);
                logger.info("Reader started reading {}", newFile);
            }
        }
    }

    private void pauseIfIdle() throws InterruptedException {
        TimeUnit.MILLISECONDS.sleep(settings.getIdlePauseMs());
    }

    /**
     * Stops the writer pool: graceful phase first, then a forced phase bounded by
     * {@code shutdownForceTimeoutSec}.
     *
     * <p>The deadline is armed <em>before</em> {@code shutdownNow()} so drain threads observe it no
     * matter which side of the interrupt they are on, and the remaining queue is accounted exactly
     * once, in the {@code finally}. Re-entry is harmless: the executor guard normally stops a second
     * caller, and if one slips through, {@link #discardRemainingQueue()} drains an already-empty queue.
     *
     * <p>An interrupt during either wait ends the shutdown immediately: the deadline is armed and
     * {@code shutdownNow()} is issued, but this thread does not wait again, so the drain threads get
     * no practical share of the forced budget and the {@code finally} discards whatever is still
     * queued. That is deliberate — an interrupted shutdown means the caller wants out now — and it
     * costs no data: the discarded items are re-read on restart.
     */
    private void shutdownPipeline() {
        if (writerExecutor != null && !writerExecutor.isShutdown()) {
            logger.info("Initiating graceful shutdown. Queue size: {}", queue.size());

            writerExecutor.shutdown();
            boolean terminated = false;

            try {
                terminated = writerExecutor.awaitTermination(
                        settings.getShutdownGracefulTimeoutSec(), TimeUnit.SECONDS);
                if (!terminated) {
                    logger.warn("Graceful shutdown timeout. Forcing shutdown.");
                    beginForcedShutdown();
                    writerExecutor.shutdownNow();

                    terminated = writerExecutor.awaitTermination(
                            settings.getShutdownForceTimeoutSec(), TimeUnit.SECONDS);
                    if (!terminated) {
                        logger.error("Writer executor did not terminate after force shutdown.");
                    }
                }
            } catch (InterruptedException _) {
                logger.warn("Interrupted during shutdown. Forcing immediate termination.");
                beginForcedShutdown();
                writerExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            } finally {
                int discarded = discardRemainingQueue();
                logWatermarkOnShutdown(terminated, discarded);
            }
        }
    }

    /**
     * Arms the forced-drain deadline. Idempotent — only the first caller sets it, so a later
     * {@code shutdownNow()} cannot extend a budget that is already running out.
     */
    private void beginForcedShutdown() {
        long budgetNanos = (long) (TimeUnit.SECONDS.toNanos(settings.getShutdownForceTimeoutSec())
                * FORCED_DRAIN_BUDGET_RATIO);
        forcedDrainDeadlineNanos.compareAndSet(NOT_FORCED, System.nanoTime() + budgetNanos);
    }

    /**
     * Milliseconds the drain loop may still spend, or {@link Long#MAX_VALUE} while the shutdown is
     * still graceful. Zero once the budget is exhausted (or when {@code shutdownForceTimeoutSec} is
     * 0, in which case the forced drain never starts).
     */
    private long remainingDrainBudgetMs() {
        long deadline = forcedDrainDeadlineNanos.get();
        if (deadline == NOT_FORCED) {
            return Long.MAX_VALUE;
        }
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    /**
     * Reports where the cursor stopped. Without this, a watermark held by an in-flight or abandoned
     * batch looks like an unexplained gap between the last persisted position and the log tail.
     */
    private void logWatermarkOnShutdown(boolean terminated, int discarded) {
        CursorWatermarkTracker tracker = watermarkTracker.get();
        if (tracker == null) {
            return;
        }
        int pending = tracker.pendingCount();
        if (pending > 0) {
            logger.warn("Cursor watermark for {} stopped at {} with {} unconfirmed batch(es) — "
                            + "they are re-read on restart (at-least-once)",
                    destination, tracker.currentWatermark(), pending);
        } else if (terminated && discarded == 0) {
            logger.info("All writer threads completed. Queue drained successfully.");
        }
    }

    /**
     * A writer thread leaves its loop for good, not by shutdown's doing — on an {@link Error}, a failure
     * that escaped the retry layer, or an interrupt from outside (#134).
     *
     * <p>Outside shutdown that breaks the session's writing: the failure goes to {@link #sessionFailure},
     * the producer stops on it, and the session fails once the pipeline is closed. The line here marks
     * the moment and names the cause; the stack trace is logged once, by the manager, with the
     * exporter's failure — and repeats of the same failure log a single WARN line there (#87).
     *
     * <p>During shutdown the session is ending anyway, so it does not fail on this: a stop that met an
     * {@code Error} is still a stop, and a configuration reload must not paint the exporter as failing.
     * The shutdown begins with the caller's token, before the pipeline shuts the writers down. Nobody
     * else reports the failure then, so the line carries the stack trace. An {@code Error} that is
     * deterministic shows again in the next session, which does fail on it.
     *
     * @param cause what stopped the thread
     */
    private void writerStopped(Throwable cause) {
        if (stopping()) {
            logger.error("Writer thread for {} stopped during shutdown", destination, cause);
            return;
        }
        if (failSession("Writing to " + destination, cause)) {
            logger.error("Writer thread for {} stopped: {}: {}; the session fails",
                    destination, cause.getClass().getSimpleName(), cause.getMessage());
        } else {
            // Another part already claimed sessionFailure; nobody else will log this cause's stack trace (#151).
            logger.error("Writer thread for {} stopped after the session had already failed",
                    destination, cause);
        }
    }

    /**
     * The cursor persister's worker died — on an {@link Error} the save threw or reported, a failure
     * that escaped its loop, or an interrupt (#138). Called on that worker, in the session's MDC.
     *
     * <p>Outside shutdown the session fails, as on a writer thread's death (ADR-0015): it would
     * otherwise write on while the cursor stays put, and the next session would re-read everything
     * written since. The persister already turns new watermarks away, so a loss confirmed from now on is
     * held, not lost. The line marks the moment; the manager logs the stack trace with the exporter's
     * failure.
     *
     * <p>During shutdown — the final save after the pipeline closed included — the session is ending
     * anyway, and it does not fail on this, by the rule of {@link #writerStopped}. The line carries the
     * stack trace then, since nobody else reports it.
     *
     * @param cause what killed the worker
     */
    private void persisterDied(Throwable cause) {
        if (stopping()) {
            logger.error("Cursor watermark persister for {} stopped during shutdown", destination, cause);
            return;
        }
        if (failSession("Saving the cursor for " + destination, cause)) {
            logger.error("Cursor watermark persister for {} stopped: {}: {}; the session fails",
                    destination, cause.getClass().getSimpleName(), cause.getMessage());
        } else {
            // Another part already claimed sessionFailure; nobody else will log this cause's stack trace (#151).
            logger.error("Cursor watermark persister for {} stopped after the session had already failed",
                    destination, cause);
        }
    }

    /**
     * Whether the session's stop has begun: the caller raised its token, or the pipeline is shutting the
     * writers down — at the end of an archive run, or once something failed the session. A part that
     * breaks from then on does not fail the session (ADR-0013, ADR-0015).
     */
    private boolean stopping() {
        return writerExecutor.isShutdown() || callerToken.get().get();
    }

    /**
     * Removes whatever is still queued at shutdown and accounts it exactly once.
     *
     * <p>The items are <em>drained</em>, not counted: {@code queue.size()} raced with drain threads
     * that were still pulling from the same queue, so the same batch could be counted as lost here
     * and written (or spilled) a moment later. Draining under {@code dispatchLock} — the lock that
     * already serializes {@code claimBatch} and the drain loop — makes each item leave the queue
     * exactly once, to exactly one owner. That holds even when {@code awaitTermination} expired and
     * drain threads are still alive, and it makes a repeat call harmless: the second one drains
     * nothing.
     *
     * @return the number of discarded events
     */
    private int discardRemainingQueue() {
        List<EventLogItem> leftover = new ArrayList<>();
        dispatchLock.lock();
        try {
            queue.drainTo(leftover);
        } finally {
            dispatchLock.unlock();
        }

        if (!leftover.isEmpty()) {
            logger.warn("Shutdown with {} items remaining in queue for {}",
                    leftover.size(), destination);
            recordUnconfirmed(leftover.size(), ExportMetrics.DISCARD_REASON_SHUTDOWN);
        }
        return leftover.size();
    }

    /**
     * Accounts events the cursor stays before for good: they never got a dispatch sequence, or their
     * batch was abandoned with the write in flight and is never confirmed. Counted here, once.
     *
     * <p>With a persisted cursor they are re-read on restart, which makes them a discard rather than
     * a loss — counting them as {@code events.lost} would inflate the SLO metric in the most common
     * situation there is, a restart under load. Without a persisted cursor nothing will bring them
     * back, so they are a genuine loss.
     *
     * <p>For an abandoned batch that loss can be an overcount. Whatever the write does later is
     * nobody's to count, and it may still deliver the batch, or the spill decorator spill it for the
     * next session to replay. Only a custom storage supplied through {@code exportStorageFactory}
     * can incur it: every built-in one persists the cursor. An overcount is the safer error for a loss
     * counter (ADR-0012).
     */
    private void recordUnconfirmed(int count, String reason) {
        if (metrics == null) {
            return;
        }
        if (cursorIsPersisted()) {
            metrics.recordDiscarded(destination, exporterName, storageQualifier, reason, count);
        } else {
            recordLostItems(count);
        }
    }

    /**
     * Accounts lost events the cursor did not reach before the session ended: the next session
     * re-reads them. Only reachable with a persisted cursor — without one the loss was already counted
     * when the batch was confirmed.
     */
    private void recordCursorHeld(long count) {
        if (metrics != null && count > 0) {
            metrics.recordDiscarded(destination, exporterName, storageQualifier,
                    ExportMetrics.DISCARD_REASON_CURSOR_HELD, count);
        }
    }

    /**
     * Whether this session's cursor actually survives a restart.
     *
     * <p>{@code positionWriter != null} is not the answer: {@link FallbackEventLogWriter} implements
     * {@code EventLogPositionWriter} unconditionally and only forwards saves when the primary writer
     * does too. With spill enabled the field is therefore never null, exactly in the configuration
     * where getting this wrong matters most.
     */
    private boolean cursorIsPersisted() {
        if (writer instanceof FallbackEventLogWriter fallback) {
            return fallback.persistsPosition();
        }
        return positionWriter != null;
    }

    private void recordLostItems(long count) {
        if (metrics != null && count > 0) {
            if (exporterName != null) {
                metrics.recordLostItems(destination, exporterName, storageQualifier, count);
            } else {
                // The destination-only overload keeps its 2.8 int signature; the cap only matters if a
                // single advance passes 2^31 events.
                metrics.recordLostItems(destination, (int) Math.min(count, Integer.MAX_VALUE));
            }
        }
    }

    /**
     * Lag from an event's source time to now, converting the event's {@code LocalDateTime} to an instant
     * via the configured {@link #zoneId}. Returns {@code null} for a null event time (the metric ignores it).
     */
    private @Nullable Duration lagFrom(@Nullable LocalDateTime eventTime) {
        if (eventTime == null) {
            return null;
        }
        return Duration.between(eventTime.atZone(zoneId).toInstant(), Instant.now());
    }

    /** Builds the cursor position from a batch's last item. */
    private static EventLogPosition positionOf(EventLogItem item) {
        return new EventLogPosition(item.getFileName(), item.getEndPosition(),
                item.getLgfEndPosition(), item.getId());
    }

    /**
     * Confirms a dispatch sequence + position to the gap-free watermark tracker and, if the contiguous
     * prefix advanced, hands the new watermark to the single-flight persister. Shared by the write path
     * ({@link WriterTask#finishBatch}) and the spill replay path (via {@link SpillWatermarkCoordinator}),
     * so it must stay safe to call from both writer threads and the replay thread — it is: the tracker and
     * persister are each internally lock-guarded. Never blocks on cursor I/O: the persister coalesces to
     * the latest value, bounds each save attempt, and retries failures.
     *
     * <p>The two calls are deliberately left as separate critical sections rather than joined under one
     * lock on this hot path. Threads therefore leave {@code confirm} in ascending order but may enter
     * {@code offer} in any order — which is fine, because the persister rejects a watermark older than
     * the highest it has already accepted, by construction rather than by trusting callers (GitLab #48).
     *
     * <p>{@code lostEvents} are the events of the batch that neither the storage nor the spill buffer
     * took. They become {@code events.lost} only once the cursor moves past the batch — when the
     * persister accepts a watermark at or beyond it. Until then a stop hands them back to the next
     * session, which re-reads them, so the ones the cursor never reaches are a discard
     * ({@code cursor_held}) instead: those behind a batch that still holds the cursor when the session
     * ends, and those confirmed after the persister closed or died — unless a watermark it accepted
     * before already covers them (ADR-0012). Without a persisted cursor nothing re-reads them, and they
     * are lost at once.
     */
    private void confirmWatermark(long seq, EventLogPosition position, int lostEvents) {
        int tracked = lostEvents;
        if (lostEvents > 0 && !cursorIsPersisted()) {
            recordLostItems(lostEvents);
            tracked = 0;
        }
        CursorWatermarkTracker tracker = watermarkTracker.get();
        if (tracker == null) {
            recordLostItems(tracked); // no session watermark: nothing holds the cursor back
            return;
        }
        CursorWatermarkTracker.Advance advance = tracker.confirm(seq, position, tracked);
        recordCursorHeld(advance.heldLoss());
        CursorWatermarkPersister persister = watermarkPersister.get();
        boolean reachesCursor = advance.watermark() == null
                || (persister != null && persister.offer(advance.watermark()));
        if (reachesCursor) {
            recordLostItems(advance.passedLoss());
        } else {
            recordCursorHeld(advance.passedLoss());
        }
    }

    @Override
    public void close() throws EventLogExporterException {
        if (disposed.compareAndSet(false, true)) {
            try {
                shutdownPipeline();
                // After the pipeline stops no new watermarks can arrive; flush the last one
                // (bounded final attempt) before the underlying writer is closed.
                CursorWatermarkPersister persister = watermarkPersister.get();
                if (persister != null) {
                    persister.close();
                }
                sealWatermark();
                closeResourcesInParallel();
            } finally {
                if (circuitBreakerBinding != null) {
                    circuitBreakerBinding.close();
                }
            }
        }
    }

    /**
     * Ends the session's cursor: lost events the watermark never reached are re-read by the next
     * session, so they are accounted as discarded. Runs after the persister closed — nothing moves the
     * cursor any more — and before the writer closes, so a write still settling there finds the tracker
     * sealed and is accounted the same way.
     */
    private void sealWatermark() {
        CursorWatermarkTracker tracker = watermarkTracker.get();
        if (tracker == null) {
            return;
        }
        long held = tracker.seal();
        if (held > 0) {
            logger.warn("{} event(s) for {} that neither the storage nor the spill buffer took stay "
                            + "before the persisted cursor — re-read on restart, counted as discarded",
                    held, destination);
            recordCursorHeld(held);
        }
    }

    private void closeResourcesInParallel() throws EventLogExporterException {
        ConcurrentLinkedQueue<Exception> exceptions = new ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>();

        addCloserThread(threads, exceptions, "reader", eventLogReader.get());
        addCloserThread(threads, exceptions, "writer", writer);

        long timeoutSec = Math.max(1L,
                (long) settings.getShutdownGracefulTimeoutSec() + settings.getShutdownForceTimeoutSec());
        boolean stillAlive = joinWithinBudget(threads, timeoutSec, exceptions);

        if (exceptions.isEmpty() && stillAlive) {
            exceptions.add(new EventLogExporterException(
                    "Resource close timed out after " + timeoutSec + "s"));
        }
        throwIfExceptions(exceptions);
    }

    /** Spawns a virtual thread that closes {@code resource} (no-op when null), collecting failures. */
    private void addCloserThread(List<Thread> threads, ConcurrentLinkedQueue<Exception> exceptions,
                                 String name, AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        threads.add(Thread.ofVirtual().start(() -> {
            try {
                resource.close();
            } catch (Exception e) {
                logger.error("Failed to close {}: {}", name, e.getMessage());
                exceptions.add(e);
            } catch (Error e) { // NOSONAR java:S1181 - see below
                // Caught on purpose (java:S1181): uncaught, it would end this thread with a trace on
                // System.err only, and close() would report success for a resource that never closed.
                logger.error("Failed to close {}", name, e);
                exceptions.add(new EventLogExporterException("Failed to close " + name, e));
            }
        }));
    }

    /**
     * Joins all closer threads under a single shared time budget (so total wait does not grow with
     * thread count), then interrupts any stragglers. Returns whether a thread remained alive.
     */
    private boolean joinWithinBudget(List<Thread> threads, long timeoutSec,
                                     ConcurrentLinkedQueue<Exception> exceptions) {
        long deadlineNanos = System.nanoTime() + timeoutSec * 1_000_000_000L;
        try {
            for (Thread t : threads) {
                long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
                if (remainingMs <= 0) {
                    break; // budget exhausted; still-alive threads handled by interruptStragglers
                }
                t.join(remainingMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exceptions.add(new EventLogExporterException("Interrupted while closing resources", e));
        }
        return interruptStragglers(threads, timeoutSec, exceptions);
    }

    /**
     * Interrupts any thread still alive after the grace budget — virtual threads respond to interrupt
     * on blocking I/O (closed channel → ClosedByInterruptException). Aliveness is recorded right after
     * each grace join (not via a later scan, which would race with interrupted-but-not-yet-exited threads).
     */
    private boolean interruptStragglers(List<Thread> threads, long timeoutSec,
                                        ConcurrentLinkedQueue<Exception> exceptions) {
        boolean stillAlive = false;
        for (Thread t : threads) {
            if (!t.isAlive()) {
                continue;
            }
            logger.warn("Resource close did not finish within {}s — interrupting", timeoutSec);
            t.interrupt();
            try {
                t.join(500); // brief grace for the interrupt to take effect
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exceptions.add(new EventLogExporterException(
                        "Interrupted while awaiting resource close", e));
                return true; // could not confirm a clean exit
            }
            if (t.isAlive()) {
                stillAlive = true;
            }
        }
        return stillAlive;
    }

    private void throwIfExceptions(ConcurrentLinkedQueue<Exception> exceptions) throws EventLogExporterException {
        if (!exceptions.isEmpty()) {
            Exception primaryCause = exceptions.poll();
            EventLogExporterException wrappedException =
                    new EventLogExporterException("Failed to close resources", primaryCause);
            for (Exception e : exceptions) {
                wrappedException.addSuppressed(e);
            }
            throw wrappedException;
        }
    }

    /**
     * Task responsible for consuming events from the queue and writing them to storage.
     * <p>
     * The task runs until interrupted or until the executor is shut down and the queue is empty.
     * On shutdown, it drains any remaining items from the queue to minimize data loss.
     */
    private class WriterTask implements Runnable {

        private final RetryStrategy retryStrategy;
        private final int maxRetryAttempts;

        WriterTask() {
            this.maxRetryAttempts = settings.getRetryAttempts();
            this.retryStrategy = new ExponentialBackoffRetry(maxRetryAttempts, settings.getRetryBaseDelayMs(), logger);
        }

        @Override
        public void run() {
            if (exportContext != null) {
                MdcContextManager.runWithContext(exportContext, this::runConsumerLoop);
            } else {
                runConsumerLoop();
            }
        }

        private void runConsumerLoop() {
            var batch = new ArrayList<EventLogItem>(settings.getPortion());
            int portion = settings.getPortion();
            long timeout = settings.getReadingTimeout();

            try {
                while (!Thread.currentThread().isInterrupted()) {
                    long seq = claimBatch(batch, portion, timeout);
                    if (seq >= 0) {
                        processBatch(seq, batch);
                    } else if (writerExecutor.isShutdown()) {
                        break;
                    }
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - broken writing fails the session
                // Not a failed write — those end in an outcome — but broken writing: an Error, thrown
                // here or reported by the write, or a failure that escaped writeBatch's retry layer.
                // This thread stops without draining.
                writerStopped(e);
                return;
            }
            if (!writerExecutor.isShutdown()) {
                // Nothing interrupts a writer outside shutdown today; if something does, a writer is
                // still gone, and it stops without draining as on an Error: what is queued is left to
                // the surviving writers, or discarded at shutdown and re-read.
                writerStopped(new IllegalStateException(
                        "Writer thread for " + destination + " was interrupted outside shutdown"));
                return;
            }

            drainRemaining(batch, portion);
        }

        /**
         * Atomically claims a batch from the queue and assigns it a monotonic dispatch
         * sequence, so sequence order matches source id order even with concurrent consumers.
         * The (cheap) claim is serialized; the (expensive) write runs outside the lock.
         *
         * <p><strong>Invariant:</strong> every sequence this method hands out MUST be passed to
         * {@link #finishBatch} exactly once, otherwise the gap-free watermark stalls
         * permanently at the missing sequence. Callers satisfy this by routing the returned
         * sequence straight into a {@code try { … } finally { finishBatch(seq, …) }} with no
         * interruptible or throwing operation in between (the {@link #positionOf} read is pure and
         * cannot fail for a non-empty batch). A {@code SPILLED} batch confirms later, through the
         * coordinator, rather than never.
         *
         * <p>There is exactly one legal exception: an {@code ABANDONED} batch is never confirmed, so
         * the watermark stops there. A batch is abandoned only when the session is ending — at the
         * forced-shutdown deadline, or because its write threw past the retry layer and the writing
         * broke (ADR-0013). That is intentional and cannot strand a running pipeline: the tracker dies
         * with the session, and the cursor simply stays at the last confirmed sequence, which is what
         * makes the abandoned events re-readable on restart.
         *
         * @return the assigned dispatch sequence, or {@code -1} if no item was available
         */
        private long claimBatch(ArrayList<EventLogItem> batch, int portion, long timeoutSec)
                throws InterruptedException {
            long sliceMs = Math.clamp(TimeUnit.SECONDS.toMillis(timeoutSec), 1L, CLAIM_POLL_SLICE_MS);
            dispatchLock.lockInterruptibly();
            try {
                EventLogItem first = queue.poll(sliceMs, TimeUnit.MILLISECONDS);
                if (first == null) {
                    return -1L;
                }
                batch.add(first);
                queue.drainTo(batch, portion - 1);
                return dispatchSeq.getAndIncrement();
            } finally {
                dispatchLock.unlock();
            }
        }

        private void processBatch(long seq, ArrayList<EventLogItem> batch) throws InterruptedException {
            EventLogItem lastItem = batch.get(batch.size() - 1);
            EventLogPosition position = positionOf(lastItem);
            LocalDateTime lastEventTime = lastItem.getDateTime();
            WriteResult result = null;
            try {
                long writeStartNanos = System.nanoTime();
                result = observeWrite(batch);
                if (result.outcome() == WriteOutcome.WRITTEN) {
                    recordWriteMetric(batch.size(), writeStartNanos);
                    if (metrics != null) {
                        metrics.recordDeliveryLag(destination, lagFrom(lastEventTime));
                    }
                }
            } catch (InterruptedException e) {
                // The write is still in flight — the interrupt aborted our wait, not the write.
                result = abandonInterrupted(batch.size());
                throw e;
            } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - the batch is abandoned and rethrown
                // The write left no outcome, and this thread is about to stop (runConsumerLoop), ending
                // the session: it fails on this, or it was stopping already. So the batch need not be
                // confirmed to keep a running cursor moving — and must not be: its fate is unknown, and
                // the next session re-reads it instead of losing it (ADR-0013). A result already decided
                // stands: a batch written before a metric threw is still written.
                result = decidedOrAbandoned(result, batch.size());
                throw e;
            } finally {
                finishBatch(seq, position, batch, result);
            }
        }

        /**
         * Best-effort drain of whatever is still queued once the writer loop has stopped for shutdown.
         *
         * <p>In the forced phase the loop is bounded by {@link #remainingDrainBudgetMs()} and each
         * batch gets a single write attempt ({@link #writeBatchOnce}) instead of the full retry
         * schedule. The budget is checked <em>before</em> a batch is taken off the queue: items left
         * in the queue are accounted exactly once by {@link #discardRemainingQueue()}, whereas a batch
         * claimed and then abandoned would have to be accounted here as well.
         *
         * <p>Scope of the deadline: it stops the loop from starting <em>new</em> work. A write already
         * in flight is bounded by {@code get(budget)} only for genuinely asynchronous writers
         * (ClickHouse, ES/OS); {@code LogstashStorage} and {@code AbstractHttpStorage} block the
         * calling thread before returning their future, so there the storage's own socket/HTTP
         * timeouts are the bound.
         */
        private void drainRemaining(ArrayList<EventLogItem> batch, int portion) {
            boolean wasInterrupted = Thread.interrupted();
            boolean draining = true;
            while (draining) {
                long budgetMs = remainingDrainBudgetMs();
                if (budgetMs <= 0) {
                    logger.warn("Forced-shutdown drain budget exhausted for {}; "
                            + "{} item(s) left in the queue", destination, queue.size());
                    break;
                }

                long seq;
                dispatchLock.lock();
                try {
                    if (queue.drainTo(batch, portion) == 0) {
                        break;
                    }
                    seq = dispatchSeq.getAndIncrement();
                } finally {
                    dispatchLock.unlock();
                }

                EventLogPosition position = positionOf(batch.get(batch.size() - 1));
                boolean interruptedNow = false;
                boolean stoppedOnError = false;
                WriteResult result = null;
                try {
                    long writeStartNanos = System.nanoTime();
                    result = budgetMs == Long.MAX_VALUE
                            ? observeWrite(batch)
                            : writeBatchOnce(batch, budgetMs);
                    if (result.outcome() == WriteOutcome.WRITTEN) {
                        recordWriteMetric(batch.size(), writeStartNanos);
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    result = abandonInterrupted(batch.size());
                    interruptedNow = true;
                } catch (RuntimeException e) {
                    // Best-effort drain during shutdown: a write without an outcome is abandoned for the
                    // next session to re-read, as in processBatch (ADR-0013), and the drain goes on. A
                    // batch whose write had settled before a metric threw keeps its outcome.
                    boolean undecided = result == null;
                    result = decidedOrAbandoned(result, batch.size());
                    if (undecided) {
                        logger.error("Unexpected write failure during drain, {} items not delivered to {}; {}",
                                batch.size(), destination, abandonedFate(), e);
                    } else {
                        logger.error("Unexpected failure during drain after the write of {} items to {} ended {}",
                                batch.size(), destination, result.outcome(), e);
                    }
                } catch (Error e) { // NOSONAR java:S1181 - ends this thread's drain, see below
                    // An Error ends this thread's drain: the batch is abandoned like any write without
                    // an outcome, and what is still queued is discarded at shutdown and re-read.
                    result = decidedOrAbandoned(result, batch.size());
                    writerStopped(e);
                    stoppedOnError = true;
                } finally {
                    finishBatch(seq, position, batch, result);
                }
                if (interruptedNow) {
                    wasInterrupted = true;
                    draining = false;
                }
                if (stoppedOnError) {
                    draining = false;
                }
            }
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }

        /**
         * Wraps {@link #writeBatch} in a child {@code onec.log.export.write} observation parented to the
         * session observation (task 8.2.1). The explicit parent makes the trace context survive the
         * producer→virtual writer-thread handoff (no thread-local propagation needed). No-op fast path when
         * tracing is disabled.
         */
        private WriteResult observeWrite(List<EventLogItem> batch) throws InterruptedException {
            ObservationRegistry registry = observationRegistry.get();
            if (registry.isNoop()) {
                return writeBatch(batch);
            }
            Observation observation = Observation.createNotStarted("onec.log.export.write", registry)
                    .parentObservation(sessionObservation.get())
                    .lowCardinalityKeyValue("destination", destination);
            observation.start();
            try (var _ = observation.openScope()) {
                return writeBatch(batch);
            } catch (Exception t) {
                observation.error(t);
                throw t;
            } finally {
                observation.stop();
            }
        }

        private WriteResult writeBatch(List<EventLogItem> batch) throws InterruptedException {
            List<EventLogItem> snapshot = snapshot(batch);
            try {
                retryStrategy.execute(
                    () -> writer.writeEventLogDataAsync(snapshot).get(),
                    () -> false
                );
                return new WriteResult(WriteOutcome.WRITTEN, null);
            } catch (RetryExhaustedException e) {
                return classifyFailure(e.getCause(), batch.size(), e, maxRetryAttempts);
            }
        }

        /**
         * Rethrows an {@link Error} the write reported — the cause of a failed future, or wrapped by the
         * spill decorator, which does not spill one — so that it breaks the writing exactly like one the
         * storage throws on this thread. Whose thread a storage runs its code on is an accident, not a
         * reason to lose the batch in one case and stop the session in the other (ADR-0013).
         *
         * <p>What counts as reported is {@link RetryStrategy#reportedError}'s call, the one the retry
         * layer stops on. An {@code Error} a storage wrapped in an exception of its own is not: that is
         * the storage's ordinary failure — spilled, or lost without the spill buffer, like any other
         * (#129).
         */
        private static void rethrowError(Throwable failure) {
            Error error = RetryStrategy.reportedError(failure);
            if (error != null) {
                throw error;
            }
        }

        /**
         * Single-attempt write for the forced-shutdown drain, bounded by {@code budgetMs}.
         *
         * <p>The retry layer is bypassed rather than cancelled: passing a "should cancel" supplier
         * that is already true makes {@code ExponentialBackoffRetry} skip every attempt and throw a
         * {@code RetryExhaustedException} with a {@code null} cause, which classifies as a plain
         * {@code LOST} — silently, because there is nothing to account against.
         */
        private WriteResult writeBatchOnce(List<EventLogItem> batch, long budgetMs)
                throws InterruptedException {
            CompletableFuture<Void> future;
            try {
                future = writer.writeEventLogDataAsync(snapshot(batch));
            } catch (RuntimeException e) {
                return classifyFailure(ExceptionUtils.unwrapCompletion(e), batch.size(), e, 1);
            }

            try {
                future.get(budgetMs, TimeUnit.MILLISECONDS);
                return new WriteResult(WriteOutcome.WRITTEN, null);
            } catch (ExecutionException e) {
                return classifyFailure(ExceptionUtils.unwrapCompletion(e), batch.size(), e, 1);
            } catch (TimeoutException _) {
                return abandonInFlight(batch.size());
            }
        }

        /**
         * Abandons a batch whose write was interrupted mid-wait, on the same rule as
         * {@link #abandonInFlight}: the interrupt aborted our {@code get()}, not the write.
         */
        private WriteResult abandonInterrupted(int batchSize) {
            logger.warn("Interrupted while waiting for {} items to {}; {}",
                    batchSize, destination, abandonedFate());
            return abandon(batchSize);
        }

        /**
         * Abandons a batch whose write did not settle within the forced-shutdown budget.
         *
         * <p>The future is deliberately not cancelled: {@code CompletableFuture.cancel} ignores
         * {@code mayInterruptIfRunning}, so a {@code runAsync} write would keep going and could still
         * succeed.
         */
        private WriteResult abandonInFlight(int batchSize) {
            logger.warn("Forced-shutdown budget expired with {} items still in flight to {}; {}",
                    batchSize, destination, abandonedFate());
            return abandon(batchSize);
        }

        /**
         * Walks away from a batch whose write is still in flight, or threw past the retry layer as the
         * session's writing broke (ADR-0013). Its fate is unknown, so the watermark is not confirmed:
         * the cursor must not move past it, and the next session re-reads it (at-least-once). If the
         * write later succeeds, or the spill decorator manages to spill it, the re-read only adds
         * expected duplicates.
         *
         * <p>Accounted here and only here, as discarded ({@code in_flight}) — or as lost when the
         * cursor does not persist and nothing will re-read it. Whatever the write does later, the
         * decorator included, counts nothing: counting at both ends would rebuild one layer up the
         * double-accounting this class forbids in the storages (ADR-0012). Without a persisted cursor
         * that loss can therefore be an overcount: the write may still deliver the batch, or the
         * decorator spill it for the next session to replay. Only a custom storage supplied through
         * {@code exportStorageFactory} gets there — every built-in one persists the cursor — and an
         * overcount is the safer error for a loss counter.
         *
         * <p>The caller logs the circumstance first, ending the line with {@link #abandonedFate} — except
         * when the writing broke: then {@link #writerStopped} logs it, and the batch's fate is in the
         * line {@code logWatermarkOnShutdown} writes as the session ends.
         */
        private WriteResult abandon(int batchSize) {
            recordUnconfirmed(batchSize, ExportMetrics.DISCARD_REASON_IN_FLIGHT);
            return new WriteResult(WriteOutcome.ABANDONED, null);
        }

        /**
         * The outcome a write that threw had already decided, or {@link #abandon} when it had none. Only
         * a write that settled can have one — a batch written before a metric threw is still written.
         */
        private WriteResult decidedOrAbandoned(@Nullable WriteResult result, int batchSize) {
            return result != null ? result : abandon(batchSize);
        }

        /** The tail of an abandoned batch's log line: what becomes of its events. */
        private String abandonedFate() {
            return cursorIsPersisted()
                    ? "the cursor stays before them, so they are re-read on restart"
                    : "without a persisted cursor nothing re-reads them, so they are lost";
        }

        /**
         * Maps a failed write to its outcome and logs it; a {@code LOST} batch is accounted by
         * {@link #finishBatch}, through the watermark. The cause must already be unwrapped:
         * {@code writeBatch} receives it from the retry layer, {@code writeBatchOnce} from
         * {@code ExecutionException} → possibly {@code CompletionException} → cause, and the
         * circuit-breaker branch below only matches on the real cause.
         *
         * <p>An {@link Error} the write reported is rethrown here first, by {@link #rethrowError}, and gets
         * no outcome (ADR-0013). One a storage wrapped in an exception of its own is classified, as that
         * storage's ordinary failure — spilled, or lost without the spill buffer (#129).
         *
         * @param cause    the unwrapped failure cause; may be null
         * @param size     number of events in the batch
         * @param thrown   the exception as caught: the one to log with the stack trace, and the one asked
         *                 whether it reports an {@code Error}
         * @param attempts how many writes were actually made — the retry budget for
         *                 {@code writeBatch}, but exactly one for {@code writeBatchOnce}, which
         *                 bypasses the retry layer entirely
         */
        private WriteResult classifyFailure(@Nullable Throwable cause, int size, Exception thrown,
                                            int attempts) {
            rethrowError(thrown);
            SpilledToBufferException spilled =
                    ExceptionUtils.findCause(cause, SpilledToBufferException.class);
            if (spilled != null) {
                logger.debug("Batch of {} items spilled to disk buffer for {}", size, destination);
                if (metrics != null && exporterName != null) {
                    metrics.recordSpilledExport(destination, exporterName, storageQualifier, size);
                }
                // SPILLED: hold the watermark — the cursor must not advance past data that is only
                // on the local spill disk. The replay (or eviction) of spillFile resolves this seq.
                return new WriteResult(WriteOutcome.SPILLED, spilled.getSpillFile());
            }
            if (writer instanceof FallbackEventLogWriter) {
                // Silent on purpose: the decorator's handleWriteFailure logs every failure leaving
                // writeEventLogDataAsync with the batch size, so a line here would only repeat it. The
                // loss is not the decorator's to count — finishBatch accounts it through the
                // watermark, like any other, so even an escape the decorator never logged (issue #37)
                // still shows in the metric.
                return new WriteResult(WriteOutcome.LOST, null);
            }
            if (cause instanceof CircuitBreakerOpenException) {
                logger.warn("Circuit breaker rejected the batch for {}, {} items not delivered: {}. "
                                + "Consider enabling spill buffer (onec.log.spill.enabled=true)",
                        destination, size, cause.getMessage());
            } else {
                logger.error("Failed to write batch after {} attempt(s), {} items not delivered to {}",
                        attempts, size, destination, thrown);
            }
            return new WriteResult(WriteOutcome.LOST, null);
        }

        /**
         * Immutable view of the batch handed to the writer.
         *
         * <p>{@code batch} is a working buffer the writer task refills each iteration, and
         * {@link #finishBatch} clears it. A storage that keeps the reference past the call — every
         * asynchronous one does, and {@code FallbackEventLogWriter} keeps it for the whole life of its
         * {@code exceptionally} stage — would otherwise observe an emptied list whenever the exporter
         * stops waiting: it would spill zero events and account zero losses for a batch of N.
         */
        private static List<EventLogItem> snapshot(List<EventLogItem> batch) {
            return List.copyOf(batch);
        }

        /**
         * Decides the cursor watermark action after a batch attempt:
         * <ul>
         *   <li>{@code SPILLED} with a spill file → register with the coordinator and do NOT confirm: the
         *       watermark is held until the spill file is replayed (or accounted on eviction). Falls back
         *       to confirming if no coordinator is attached, so the pipeline can never deadlock.</li>
         *   <li>{@code SPILLED} <em>without</em> a spill file → there is nothing to register, so replay can
         *       never resolve this sequence. Confirmed with its events as lost. Confirming is not optional:
         *       {@code CursorWatermarkTracker} requires every claimed sequence to be confirmed exactly
         *       once, and skipping it would stall the contiguous prefix forever — the cursor would stop
         *       advancing for the whole session, not just for this batch, while {@code pending} grew
         *       without bound. Structurally unreachable since {@code SpilledToBufferException} always
         *       carries the file; kept as a guard for any future throw site.</li>
         *   <li>{@code WRITTEN} → confirm so the watermark advances.</li>
         *   <li>{@code LOST} → confirm with the batch's events as lost. {@code LOST} must advance — no
         *       replay will ever confirm it, and holding it would freeze the cursor forever. The events
         *       count as lost once the cursor moves past them ({@link #confirmWatermark}).</li>
         *   <li>{@code ABANDONED} → neither. The write is still in flight — the forced-shutdown deadline
         *       expired, or an interrupt ended the wait — or it threw past the retry layer and the
         *       session ends on it, so its fate is unknown and the cursor must not move past it. This is
         *       the one sequence that is never confirmed; see {@link #claimBatch}. Accounted when
         *       abandoned.</li>
         *   <li>{@code null} — no outcome recorded: every path that leaves the write without one
         *       abandons the batch first, so only a failure while accounting the abandonment gets here.
         *       Treated as {@code ABANDONED}, unaccounted: before #134 the batch was confirmed as lost
         *       here, which let the cursor pass a batch whose fate nobody knew.</li>
         * </ul>
         *
         * <p>{@code case null} also makes the switch an enhanced one, which the compiler requires to be
         * exhaustive: an outcome added later cannot fall through without a decision.
         */
        private void finishBatch(long seq, EventLogPosition position,
                                 ArrayList<EventLogItem> batch, @Nullable WriteResult result) {
            try {
                switch (result == null ? null : result.outcome()) {
                    case null -> { /* abandoned, but accounting it threw; see above */ }
                    case LOST -> confirmWatermark(seq, position, batch.size());
                    case WRITTEN -> confirmWatermark(seq, position, 0);
                    case SPILLED -> settleSpilled(seq, position, batch.size(), result.spillFile());
                    case ABANDONED -> { /* never confirmed: accounted when abandoned */ }
                }
            } finally {
                batch.clear();
            }
        }

        /** Settles a {@code SPILLED} batch; see {@link #finishBatch}. */
        private void settleSpilled(long seq, EventLogPosition position, int batchSize,
                                   @Nullable Path spillFile) {
            SpillWatermarkCoordinator coordinator = spillCoordinator.get();
            if (spillFile == null) {
                // Silently confirming here is what the cursor used to do: it advanced past data
                // that only ever reached the spill disk and was never registered for replay. The
                // data is unrecoverable either way, so the watermark must still advance — holding
                // it would freeze the cursor for the entire session — but the loss is now
                // accounted and loud instead of invisible.
                logger.error("Batch of {} items was spilled without a spill file (seq={}); "
                                + "replay can never resolve it, so its {} items are not delivered",
                        batchSize, seq, batchSize);
                confirmWatermark(seq, position, batchSize);
            } else if (coordinator != null) {
                coordinator.register(spillFile, seq, position, batchSize);
            } else {
                // No coordinator to hold it: confirming keeps the pipeline from deadlocking.
                confirmWatermark(seq, position, 0);
            }
        }

        private void recordWriteMetric(int batchSize, long startNanos) {
            if (metrics != null) {
                long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                if (exporterName != null) {
                    metrics.recordExport(destination, exporterName, storageQualifier, batchSize, durationMs);
                    metrics.recordBatchSize(exporterName, storageQualifier, batchSize);
                } else {
                    metrics.recordExport(destination, batchSize, durationMs);
                    metrics.recordBatchSize(destination, null, batchSize);
                }
            }
        }
    }
}
