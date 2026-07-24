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
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.cursor.CursorWatermarkPersister;
import com.onec.log.exporter.cursor.CursorWatermarkTracker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.exporter.retry.RetryStrategy;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpilledToBufferException;
import com.onec.log.exporter.spill.SpillWatermarkCoordinator;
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
import java.util.Optional;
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

    /** Outcome of a single batch write, distinguishing spill (hold cursor) from loss (advance cursor). */
    private enum WriteOutcome { WRITTEN, SPILLED, LOST }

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

        if (metrics != null) {
            if (exporterName != null) {
                metrics.initializeForExporter(destination, exporterName);
            } else {
                metrics.initializeForDestination(destination);
            }
        }

        validateSettings();

        int queueCapacity = settings.getPortion() * settings.getCollectedFactor();
        this.queue = new ArrayBlockingQueue<>(queueCapacity);
        this.writerExecutor = Executors.newVirtualThreadPerTaskExecutor();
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
     * @throws EventLogExporterException if a critical error occurs during initialization or processing.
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

        int threads = settings.getWritingMaxDop();
        for (int i = 0; i < threads; i++) {
            writerExecutor.submit(new WriterTask());
        }

        if (metrics != null && exportContext != null) {
            metrics.registerQueueGauge(
                    exportContext.databaseName(),
                    queue::size,
                    () -> queue.size() + queue.remainingCapacity()
            );
        }

        this.sessionObservation.set(Observation.createNotStarted("onec.log.export.session", observationRegistry.get())
                .lowCardinalityKeyValue("destination", destination)
                .start());
        try {
            initializeReader();
            processEventLoop(cancellationToken);
        } finally {
            shutdownPipeline();
            Observation session = sessionObservation.get();
            if (session != null) {
                session.stop();
            }
        }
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
        if (positionWriter == null) {
            logger.warn("Writer {} does not support explicit cursor persistence "
                    + "(EventLogPositionWriter); resume position will not advance.", destination);
        } else {
            this.watermarkPersister.set(new CursorWatermarkPersister(positionWriter, destination,
                    WATERMARK_SAVE_TIMEOUT, WATERMARK_RETRY_DELAY, WATERMARK_WARN_INTERVAL, logger));
        }

        // RPO-safe spill: when the writer buffers to disk, hold the cursor back for spilled batches
        // and advance it only when they are replayed (or accounted as lost on eviction). The
        // coordinator bridges the replay service to this session's watermark. See docs/design/spill-rpo.md.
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
            if (position == null) {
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
     * Holds the admission state across the read loop. A work-admission slot is acquired only when
     * there is an item to process (busy) and released as soon as the reader catches up to the tail
     * (idle), so {@code max-concurrent-exporters} throttles active draining rather than live sessions.
     */
    private static final class AdmissionState {
        boolean held;
        long sinceMs;
    }

    private void processEventLoop(AtomicBoolean cancellationToken) throws InterruptedException {
        CancellationToken readerCancellationToken = cancellationToken::get;
        AdmissionState admission = new AdmissionState();

        try {
            while (!cancellationToken.get()) {
                if (!processSingleEvent(cancellationToken, readerCancellationToken, admission)) {
                    return; // cancelled while waiting for a work-admission slot
                }
            }
        } finally {
            releaseAdmission(admission);
        }
    }

    /**
     * @return {@code false} if cancellation was observed while waiting for an admission slot
     *         (the loop must stop); {@code true} otherwise.
     */
    private boolean processSingleEvent(AtomicBoolean cancellationToken,
                                       CancellationToken readerCancellationToken,
                                       AdmissionState admission) throws InterruptedException {
        EventLogItem item = null;
        boolean timedOut = false;

        long startTime = System.currentTimeMillis();
        try {
            item = eventLogReader.get().readNextEventLogItem(readerCancellationToken);
        } catch (EventLogReaderTimeoutException _) {
            timedOut = true;
        }

        if (item != null) {
            if (!ensureAdmitted(admission, readerCancellationToken)) {
                return false;
            }
            dispatchReadItem(item, startTime, cancellationToken);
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
            admission.sinceMs = System.currentTimeMillis();
        } else if (busyLeaseMs > 0 && System.currentTimeMillis() - admission.sinceMs > busyLeaseMs) {
            workAdmission.get().release();
            admission.held = false;
            if (!workAdmission.get().acquire(token)) {
                return false;
            }
            admission.held = true;
            admission.sinceMs = System.currentTimeMillis();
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
    private void dispatchReadItem(EventLogItem item, long startTime, AtomicBoolean cancellationToken)
            throws InterruptedException {
        recordReadMetric(startTime);
        if (metrics != null) {
            metrics.recordIngestLag(destination, lagFrom(item.getDateTime()));
        }
        if (cancellationToken.get()) {
            // Cancellation in flight: try to hand the already-read event to the queue so
            // the consumers' drain phase can still write it. Only count it lost if the
            // queue cannot accept it (full while shutting down).
            if (!queue.offer(item)) {
                recordLostItems(1);
            }
        } else if (!queue.offer(item)) {
            if (metrics != null && exporterName != null) {
                metrics.recordQueueBlocked(exporterName);
            }
            enqueueBlocking(item, cancellationToken);
        }
        checkFileChange();
    }

    private void enqueueBlocking(EventLogItem item, AtomicBoolean cancellationToken) throws InterruptedException {
        long pollMs = Math.max(50L, settings.getIdlePauseMs());
        while (!cancellationToken.get()) {
            if (queue.offer(item, pollMs, TimeUnit.MILLISECONDS)) {
                return;
            }
        }
        // Cancelled while waiting: do not drop silently, record as lost for accounting.
        recordLostItems(1);
    }

    private void recordReadMetric(long startTime) {
        String lgpFile = currentLgpFile.get();
        if (metrics != null && lgpFile != null) {
            long duration = System.currentTimeMillis() - startTime;
            metrics.recordRead(lgpFile, 1, duration);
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

    private void shutdownPipeline() {
        if (writerExecutor != null && !writerExecutor.isShutdown()) {
            logger.info("Initiating graceful shutdown. Queue size: {}", queue.size());

            writerExecutor.shutdown();

            try {
                if (!writerExecutor.awaitTermination(settings.getShutdownGracefulTimeoutSec(), TimeUnit.SECONDS)) {
                    logger.warn("Graceful shutdown timeout. Forcing shutdown.");
                    writerExecutor.shutdownNow();

                    if (!writerExecutor.awaitTermination(settings.getShutdownForceTimeoutSec(), TimeUnit.SECONDS)) {
                        logger.error("Writer executor did not terminate after force shutdown.");
                    }
                    recordShutdownLostItems();
                } else {
                    recordShutdownLostItems();
                    if (queue.isEmpty()) {
                        logger.info("All writer threads completed. Queue drained successfully.");
                    }
                }
            } catch (InterruptedException _) {
                logger.warn("Interrupted during shutdown. Forcing immediate termination.");
                writerExecutor.shutdownNow();
                recordShutdownLostItems();
                Thread.currentThread().interrupt();
            }
        }
    }

    private void recordShutdownLostItems() {
        int lostCount = queue.size();
        if (lostCount > 0) {
            logger.warn("Shutdown with {} items remaining in queue for {}", lostCount, destination);
            recordLostItems(lostCount);
        }
    }

    private void recordLostItems(int count) {
        if (metrics != null) {
            if (exporterName != null) {
                metrics.recordLostItems(destination, exporterName, count);
            } else {
                metrics.recordLostItems(destination, count);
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
     * ({@link WriterTask#confirmAndPersist}) and the spill replay path (via {@link SpillWatermarkCoordinator}),
     * so it must stay safe to call from both writer threads and the replay thread — it is: the tracker and
     * persister are each internally lock-guarded.
     */
    private void confirmWatermark(long seq, EventLogPosition position) {
        CursorWatermarkTracker tracker = watermarkTracker.get();
        if (tracker == null) {
            return;
        }
        Optional<EventLogPosition> advanced = tracker.confirm(seq, position);
        CursorWatermarkPersister persister = watermarkPersister.get();
        if (advanced.isPresent() && persister != null) {
            persister.offer(advanced.get());
        }
    }

    @Override
    public void close() throws EventLogExporterException {
        if (disposed.compareAndSet(false, true)) {
            shutdownPipeline();
            // After the pipeline stops no new watermarks can arrive; flush the last one
            // (bounded final attempt) before the underlying writer is closed.
            CursorWatermarkPersister persister = watermarkPersister.get();
            if (persister != null) {
                persister.close();
            }
            closeResourcesInParallel();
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
            } catch (RuntimeException e) {
                // Unexpected failure (a bug escaping writeBatch's retry/circuit-breaker layer):
                // log the stack trace once and terminate the writer without draining.
                logger.error("Writer loop stopped on unexpected failure for {}", destination, e);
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
         * {@link #confirmAndPersist} exactly once, otherwise the gap-free watermark stalls
         * permanently at the missing sequence. Callers satisfy this by routing the returned
         * sequence straight into a {@code try { … } finally { confirmAndPersist(seq, …) }} with no
         * interruptible or throwing operation in between (the {@link #positionOf} read is pure and
         * cannot fail for a non-empty batch).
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
                long writeStart = System.currentTimeMillis();
                result = observeWrite(batch);
                if (result.outcome() == WriteOutcome.WRITTEN) {
                    recordWriteMetric(batch.size(), writeStart);
                    if (metrics != null) {
                        metrics.recordDeliveryLag(destination, lagFrom(lastEventTime));
                    }
                }
            } catch (InterruptedException e) {
                // Neither written nor spilled (writeBatch accounts those itself), so record it as lost.
                // finishBatch then advances the watermark over it, taking the null-result LOST path.
                logger.warn("Interrupted during write, {} items lost for {}", batch.size(), destination);
                recordLostItems(batch.size());
                throw e;
            } catch (RuntimeException e) {
                // Account the lost items here; the stack trace is logged once by runConsumerLoop,
                // which the rethrow unwinds to (the writer executor would otherwise swallow it).
                recordLostItems(batch.size());
                throw e;
            } finally {
                finishBatch(seq, position, batch, result);
            }
        }

        private void drainRemaining(ArrayList<EventLogItem> batch, int portion) {
            boolean wasInterrupted = Thread.interrupted();
            boolean draining = true;
            while (draining) {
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
                WriteResult result = null;
                try {
                    long writeStart = System.currentTimeMillis();
                    result = observeWrite(batch);
                    if (result.outcome() == WriteOutcome.WRITTEN) {
                        recordWriteMetric(batch.size(), writeStart);
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    logger.warn("Interrupted during drain, {} items lost", batch.size());
                    recordLostItems(batch.size());
                    interruptedNow = true;
                } catch (RuntimeException e) {
                    // Best-effort drain during shutdown: account the items, let finishBatch
                    // keep the watermark contiguous, and keep draining.
                    logger.error("Unexpected write failure during drain, {} items lost for {}",
                            batch.size(), destination, e);
                    recordLostItems(batch.size());
                } finally {
                    finishBatch(seq, position, batch, result);
                }
                if (interruptedNow) {
                    wasInterrupted = true;
                    draining = false;
                }
            }
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }

        /**
         * Confirms the batch to the gap-free watermark (shared logic in {@link #confirmWatermark}).
         * Never blocks on cursor I/O: the persister coalesces to the latest value, bounds each save
         * attempt, and retries failures.
         */
        private void confirmAndPersist(long seq, EventLogPosition position) {
            confirmWatermark(seq, position);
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
            try {
                retryStrategy.execute(
                    () -> writer.writeEventLogDataAsync(batch).get(),
                    () -> Thread.currentThread().isInterrupted()
                );
                return new WriteResult(WriteOutcome.WRITTEN, null);
            } catch (RetryExhaustedException e) {
                Throwable cause = e.getCause();
                SpilledToBufferException spilled = findSpilled(cause);
                if (spilled != null) {
                    logger.debug("Batch of {} items spilled to disk buffer for {}",
                            batch.size(), destination);
                    if (metrics != null && exporterName != null) {
                        metrics.recordSpilledExport(destination, exporterName, batch.size());
                    }
                    // SPILLED: hold the watermark — the cursor must not advance past data that is only
                    // on the local spill disk. The replay (or eviction) of spillFile resolves this seq.
                    return new WriteResult(WriteOutcome.SPILLED, spilled.getSpillFile());
                }
                if (writer instanceof FallbackEventLogWriter) {
                    // Terminal handler: it already logged the outcome and recorded the
                    // lost items. Do not re-count here (avoids double counting).
                    return new WriteResult(WriteOutcome.LOST, null);
                }
                if (cause instanceof CircuitBreakerOpenException) {
                    logger.warn("Circuit breaker OPEN for {}, {} items lost. "
                                    + "Consider enabling spill buffer (onec.log.spill.enabled=true)",
                            destination, batch.size());
                } else {
                    logger.error("Failed to write batch after {} attempts, {} items lost to {}",
                            maxRetryAttempts, batch.size(), destination, e);
                }
                recordLostItems(batch.size());
                return new WriteResult(WriteOutcome.LOST, null);
            }
        }

        private static SpilledToBufferException findSpilled(Throwable throwable) {
            Throwable current = throwable;
            while (current != null) {
                if (current instanceof SpilledToBufferException spilled) {
                    return spilled;
                }
                current = current.getCause();
            }
            return null;
        }

        /**
         * Decides the cursor watermark action after a batch attempt:
         * <ul>
         *   <li>{@code SPILLED} → register with the coordinator and do NOT confirm: the watermark is held
         *       until the spill file is replayed (or accounted on eviction). Falls back to confirming if
         *       no coordinator is attached, so the pipeline can never deadlock.</li>
         *   <li>{@code WRITTEN} or {@code LOST} (incl. exception paths where {@code result == null}) →
         *       confirm so the watermark advances. {@code LOST} must advance — the data is gone and no
         *       replay will ever confirm it; holding it would freeze the cursor forever.</li>
         * </ul>
         */
        private void finishBatch(long seq, EventLogPosition position,
                                 ArrayList<EventLogItem> batch, @Nullable WriteResult result) {
            try {
                SpillWatermarkCoordinator coordinator = spillCoordinator.get();
                if (result != null && result.outcome() == WriteOutcome.SPILLED
                        && result.spillFile() != null && coordinator != null) {
                    coordinator.register(result.spillFile(), seq, position, batch.size());
                } else {
                    confirmAndPersist(seq, position);
                }
            } finally {
                batch.clear();
            }
        }

        private void recordWriteMetric(int batchSize, long startTime) {
            if (metrics != null) {
                long duration = System.currentTimeMillis() - startTime;
                if (exporterName != null) {
                    metrics.recordExport(destination, exporterName, batchSize, duration);
                    metrics.recordBatchSize(exporterName, batchSize);
                } else {
                    metrics.recordExport(destination, batchSize, duration);
                    metrics.recordBatchSize(destination, batchSize);
                }
            }
        }
    }
}
