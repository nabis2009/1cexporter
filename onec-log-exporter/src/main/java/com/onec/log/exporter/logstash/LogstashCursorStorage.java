package com.onec.log.exporter.logstash;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.EventLogPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.retry.RetryStrategy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * File-based cursor storage for Logstash integration.
 *
 * <p>Since Logstash HTTP Input plugin does not support read operations,
 * this class provides a local file-based mechanism for storing and retrieving
 * the cursor position. The cursor enables crash recovery by tracking the last
 * successfully exported position in the source log file.
 *
 * <p>Key features:
 * <ul>
 *   <li>In-place overwrite with RandomAccessFile("rwd") for data sync on each write</li>
 *   <li>Graceful recovery from corrupted cursor (re-export from beginning)</li>
 *   <li>Thread-safe read/write operations with ReadWriteLock</li>
 *   <li>JSON serialization for human-readable cursor files</li>
 * </ul>
 *
 * <p>The cursor file format is JSON:
 * <pre>
 * {
 *   "fileName": "24010100.lgp",
 *   "endPosition": 12345,
 *   "lgfEndPosition": 678,
 *   "id": 42
 * }
 * </pre>
 *
 * @see EventLogPosition
 */
public class LogstashCursorStorage implements AutoCloseable {

    private static final int DEFAULT_CURSOR_RETRY_ATTEMPTS = 2;
    private static final long DEFAULT_CURSOR_RETRY_BASE_DELAY_MS = 500L;
    public static final int DEFAULT_FLUSH_INTERVAL_SECONDS = 5;

    private static final JsonMapper MAPPER = ObjectMapperFactory.createDefault();

    private final Logger logger;
    private final Path cursorFilePath;
    private final ExecutorService executorService;
    private final boolean ownsExecutor;
    private final RetryStrategy retryStrategy;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final AtomicReference<EventLogPosition> pendingPosition = new AtomicReference<>();
    private final ScheduledExecutorService flushScheduler;

    /**
     * Highest id already written to disk; guarded by {@link #lock}'s write lock.
     *
     * <p>Deliberately starts at {@link Long#MIN_VALUE} instead of being seeded from the cursor file:
     * the guarantee this provides is monotonicity <em>within the lifetime of this instance</em>,
     * which is exactly what was violated. Seeding from disk would add a failure mode far worse than
     * the one being fixed — if the reader's id counter ever restarted below the persisted value, the
     * new run could not write the cursor at all.
     */
    private long lastPersistedId = Long.MIN_VALUE;

    /** Keeps the newer of two positions, ordered by id. Must stay side-effect free — see below. */
    private static final java.util.function.BinaryOperator<EventLogPosition> KEEP_NEWER =
            (current, next) -> current == null || next.getId() > current.getId() ? next : current;

    /**
     * Creates a new cursor storage with the specified file path.
     *
     * @param cursorFilePath the path to the cursor file; must not be null
     * @throws NullPointerException if cursorFilePath is null
     */
    public LogstashCursorStorage(Path cursorFilePath) {
        this(cursorFilePath, null, null);
    }

    public LogstashCursorStorage(Path cursorFilePath, Logger logger) {
        this(cursorFilePath, logger, null);
    }

    public LogstashCursorStorage(Path cursorFilePath, Logger logger, ExecutorService executorService) {
        this(cursorFilePath, logger, executorService,
             DEFAULT_CURSOR_RETRY_ATTEMPTS, DEFAULT_CURSOR_RETRY_BASE_DELAY_MS);
    }

    public LogstashCursorStorage(Path cursorFilePath, Logger logger,
                                 int retryAttempts, long retryBaseDelayMs) {
        this(cursorFilePath, logger, null, retryAttempts, retryBaseDelayMs,
                DEFAULT_FLUSH_INTERVAL_SECONDS);
    }

    public LogstashCursorStorage(Path cursorFilePath, Logger logger, ExecutorService executorService,
                                 int retryAttempts, long retryBaseDelayMs) {
        this(cursorFilePath, logger, executorService, retryAttempts, retryBaseDelayMs,
                DEFAULT_FLUSH_INTERVAL_SECONDS);
    }

    public LogstashCursorStorage(Path cursorFilePath, Logger logger, ExecutorService executorService,
                                 int retryAttempts, long retryBaseDelayMs,
                                 int flushIntervalSeconds) {
        this.cursorFilePath = Objects.requireNonNull(cursorFilePath, "cursorFilePath must not be null");
        this.logger = logger != null ? logger : LoggerFactory.getLogger(LogstashCursorStorage.class);
        this.ownsExecutor = (executorService == null);
        this.executorService = ownsExecutor ? Executors.newVirtualThreadPerTaskExecutor() : executorService;
        this.retryStrategy = new ExponentialBackoffRetry(retryAttempts, retryBaseDelayMs, this.logger);

        int interval = Math.max(1, flushIntervalSeconds);
        this.flushScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cursor-flush-" + cursorFilePath.getFileName());
            t.setDaemon(true);
            return t;
        });
        this.flushScheduler.scheduleWithFixedDelay(this::flushPending, interval, interval, TimeUnit.SECONDS);
    }

    /**
     * Reads the cursor position from the file asynchronously.
     *
     * @return a future containing the cursor position, or null if the file
     *         does not exist or cannot be read
     */
    public CompletableFuture<EventLogPosition> readPositionAsync() {
        if (closed.get()) {
            throw new IllegalStateException("LogstashCursorStorage is already closed");
        }
        return CompletableFuture.supplyAsync(this::readPositionSync, executorService);
    }

    /**
     * Reads the cursor position from the file synchronously.
     *
     * <p>Returns the pending (not yet flushed) position when there is one, and falls back to the
     * durable file otherwise.
     *
     * <p><strong>The read path is not monotonic.</strong> {@link #flushClaimed()} keeps the
     * <em>file</em> from going backwards; it does not extend that guarantee to this method. A
     * straggling {@link #savePositionSync(EventLogPosition)} carrying {@code P_old} that lands after
     * {@code P_new} has been flushed and the pending slot drained parks {@code P_old} in the pending
     * slot, and every read until the next flush discards it will see {@code P_old} rather than the
     * durable {@code P_new}.
     *
     * <p>The window is bounded by the flush interval, and the consequence stays inside at-least-once
     * semantics: resuming from {@code P_old} replays already-exported events (duplicates), it never
     * skips any (no gap). Callers that need the durable value must {@link #flush()} first.
     *
     * @return the cursor position, or null if the file does not exist or cannot be read
     */
    public EventLogPosition readPositionSync() {
        EventLogPosition cached = pendingPosition.get();
        if (cached != null) {
            return cached;
        }

        lock.readLock().lock();
        try {
            if (!Files.exists(cursorFilePath)) {
                logger.debug("Cursor file does not exist: {}", cursorFilePath);
                return null;
            }

            byte[] content = Files.readAllBytes(cursorFilePath);
            CursorDocument doc = MAPPER.readValue(content, CursorDocument.class);
            logger.debug("Read cursor position: fileName={}, endPosition={}, id={}",
                    doc.fileName(), doc.endPosition(), doc.id());
            return new EventLogPosition(doc.fileName(), doc.endPosition(), doc.lgfEndPosition(), doc.id());
        } catch (IOException | JacksonException e) {
            logger.warn("Failed to read cursor file {}: {}", cursorFilePath, e.getMessage());
            return null;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Saves the cursor position to the file asynchronously.
     *
     * @param position the position to save; must not be null
     * @return a future that completes when the save operation finishes
     * @throws NullPointerException if position is null
     */
    public CompletableFuture<Void> savePositionAsync(EventLogPosition position) {
        Objects.requireNonNull(position, "position must not be null");
        if (closed.get()) {
            throw new IllegalStateException("LogstashCursorStorage is already closed");
        }
        return CompletableFuture.runAsync(() -> savePositionSync(position), executorService);
    }

    /**
     * Buffers the cursor position for periodic flush to disk (write-behind).
     *
     * <p>The position is stored in an {@link AtomicReference} and flushed to disk
     * by a background scheduler every {@code flushIntervalSeconds}. Intermediate
     * positions are coalesced — only the latest position is written.
     *
     * <p>Call {@link #flush()} to force an immediate write when durability is required
     * (e.g., after a successful batch send).
     *
     * <p>An older position never displaces a newer one. Callers do serialize their watermarks
     * ({@code EventLogPositionWriter} requires it), but the calls still race here: storages issue
     * {@code savePositionAsync(p).thenRun(this::flush)} as two independent async stages, and
     * {@code CursorWatermarkPersister} abandons an attempt once {@code saveTimeout} elapses and
     * issues the next one without waiting for the abandoned task to finish. A plain {@code set}
     * would then let the straggler overwrite the newer position and roll the durable cursor back.
     *
     * @param position the position to save; must not be null
     * @throws NullPointerException if position is null
     */
    public void savePositionSync(EventLogPosition position) {
        Objects.requireNonNull(position, "position must not be null");
        EventLogPosition merged = pendingPosition.accumulateAndGet(position, KEEP_NEWER);

        // Checked out here, not inside KEEP_NEWER: an accumulator function may be re-applied on CAS
        // retry, so a log call there would duplicate. Ids are unique by construction (the reader
        // increments a counter per event), so equal ids carrying different positions mean the
        // invariant this ordering relies on is broken — worth saying so rather than silently
        // picking a winner.
        if (merged != position
                && merged.getId() == position.getId()
                && merged.getEndPosition() != position.getEndPosition()) {
            logger.debug("Cursor positions share id {} but differ in endPosition: kept {}, dropped {}",
                    position.getId(), merged.getEndPosition(), position.getEndPosition());
        }
    }

    // Package-private test seam: allows injecting a write failure or Error on the scheduled flush path.
    void doSavePosition(EventLogPosition position) {
        lock.writeLock().lock();
        try {
            ensureParentDirectoryExists();

            CursorDocument doc = new CursorDocument(
                    position.getFileName(),
                    position.getEndPosition(),
                    position.getLgfEndPosition(),
                    position.getId()
            );

            byte[] content = MAPPER.writeValueAsBytes(doc);

            try (var raf = new java.io.RandomAccessFile(cursorFilePath.toFile(), "rwd")) {
                raf.setLength(0);
                raf.write(content);
            }

            logger.debug("Saved cursor position: fileName={}, endPosition={}, id={}",
                    position.getFileName(), position.getEndPosition(), position.getId());
        } catch (IOException | JacksonException e) {
            throw new LogstashStorageException("Failed to save cursor position to " + cursorFilePath, e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Deletes the cursor file if it exists.
     *
     * <p>Also resets the monotonic guard: deleting the cursor means "export from scratch", and a
     * guard still holding the deleted file's highest id would silently reject every position of the
     * fresh run — turning {@code delete()} into a no-op that leaves no trace.
     *
     * @return true if the file was deleted, false if it did not exist
     */
    public boolean delete() {
        lock.writeLock().lock();
        try {
            boolean deleted = Files.deleteIfExists(cursorFilePath);
            if (deleted) {
                logger.debug("Deleted cursor file: {}", cursorFilePath);
            }
            lastPersistedId = Long.MIN_VALUE;
            pendingPosition.set(null);
            return deleted;
        } catch (IOException e) {
            logger.warn("Failed to delete cursor file {}: {}", cursorFilePath, e.getMessage());
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns the path to the cursor file.
     *
     * @return the cursor file path
     */
    public Path getCursorFilePath() {
        return cursorFilePath;
    }

    private void ensureParentDirectoryExists() throws IOException {
        Path parent = cursorFilePath.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
            logger.debug("Created parent directory: {}", parent);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        flushScheduler.shutdown();
        try {
            if (!flushScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                flushScheduler.shutdownNow();
            }
        } catch (InterruptedException _) {
            flushScheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        flushOnClose();
        if (ownsExecutor) {
            executorService.close();
            logger.debug("LogstashCursorStorage ExecutorService shut down.");
        }
    }

    /**
     * Writes the pending position to disk now and reports a write that failed.
     *
     * <p>Storages call it right after {@link #savePositionAsync} when {@code CursorWatermarkPersister}
     * saves a watermark, and the persister reads a normal return as "the cursor is on disk": it records
     * the id as persisted and counts no failure. A failed write therefore throws instead of logging and
     * returning. Swallowed, it never reached {@code onec.log.cursor.failures} or the persister's retry,
     * and the failures of every cursor kept here — Logstash, Loki, Alloy, VictoriaLogs and File — went
     * uncounted (GitLab #138). When this throws the position is back in the pending slot, so the next
     * flush, the persister's retry or the periodic one, writes it.
     *
     * <p>A normal return with nothing written is still a success: the pending slot was empty because an
     * earlier flush already wrote it, or the position was a straggler the file is already past.
     *
     * @throws LogstashStorageException if the write fails on I/O or serialization; any other unchecked
     *                                  exception of the write passes through as is, the position
     *                                  restored all the same
     */
    public void flush() {
        flushClaimed();
    }

    private void flushPending() {
        try {
            // The retry wrapper stays OUTSIDE the lock on purpose: its backoff sleeps between
            // attempts, and holding the write lock across them would block every writer thread for
            // the duration.
            retryStrategy.execute(() -> {
                flushClaimed();
                return null;
            }, closed::get);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.warn("Failed to flush cursor position to disk: {}", e.getMessage());
        } catch (Error e) { // NOSONAR java:S1181 - scheduled task must survive Error instead of cancelling forever (#141)
            logger.error("Unexpected error flushing cursor position to disk; scheduled flushes will continue", e);
        }
    }

    /** The final flush on {@link #close}: nobody is left to report a failed write to, so it is logged. */
    private void flushOnClose() {
        try {
            flushClaimed();
        } catch (Exception e) {
            logger.warn("Failed to flush cursor position: {}", e.getMessage());
        }
    }

    /**
     * Claims the pending position and writes it, all under one write-lock acquisition.
     *
     * <p>The single critical section is the point of this method. Claiming outside the lock — as
     * both callers used to — lets two threads take {@code P1} and {@code P2}, then acquire the lock
     * in the opposite order and leave {@code P1} on disk: a rollback with no error anywhere. It also
     * opens a window where {@code pendingPosition} is already {@code null} while the file still
     * holds the older value, and {@link #readPositionSync()}'s fast path reads {@code
     * pendingPosition} without the lock — it would hand out a stale position.
     *
     * <p>Restoring a failed write goes through the same keep-newer merge rather than
     * {@code compareAndSet(null, position)}: "pending is empty" is not the same question as "is this
     * still the newest position", and answering the first one resurrects superseded positions.
     *
     * <p>The straggler branch below stays even though {@code CursorWatermarkPersister} now hands out
     * strictly increasing ids (GitLab #48): the persister abandons a save once {@code saveTimeout}
     * elapses <em>without cancelling it</em>, so an older write can still arrive here after a newer one
     * — and the flush scheduler races {@code savePositionSync} independently of the persister. It is
     * this backend's second line of defence, and #50 added the equivalent to Elasticsearch/OpenSearch
     * (an external-versioned conditional write) rather than removing it here.
     *
     * <p>The branch returns silently rather than signalling upwards, and that is deliberate. Nothing
     * durable is wrong when it fires: the file already holds a <em>newer</em> position than the one
     * being dropped. Reporting it as a failure would make {@link #flushPending}'s retry wrapper re-run
     * a write that can only take the same branch again, and would tick {@code onec.log.cursor.failures}
     * — the metric the runbooks read as "the cursor storage is down". The only cost is that the
     * persister's {@code lastPersistedId} then records an id it did not actually write; that
     * diagnostic errs low (the durable cursor is ahead of it), never high.
     *
     * @throws LogstashStorageException if the write fails on I/O or serialization; any other unchecked
     *                                  exception of the write passes through as is, the position
     *                                  restored all the same
     */
    private void flushClaimed() {
        lock.writeLock().lock();
        try {
            EventLogPosition position = pendingPosition.getAndSet(null);
            if (position == null) {
                return;
            }
            if (position.getId() <= lastPersistedId) {
                // A straggler that lost the race; the durable cursor is already at or past it.
                return;
            }
            try {
                doSavePosition(position);
                lastPersistedId = position.getId();
            } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - restore pending position before rethrowing
                pendingPosition.accumulateAndGet(position, KEEP_NEWER);
                throw e;
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Internal record for JSON serialization of cursor data.
     */
    record CursorDocument(String fileName, long endPosition, long lgfEndPosition, long id) {}
}
