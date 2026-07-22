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
     * @param position the position to save; must not be null
     * @throws NullPointerException if position is null
     */
    public void savePositionSync(EventLogPosition position) {
        Objects.requireNonNull(position, "position must not be null");
        pendingPosition.set(position);
    }

    private void doSavePosition(EventLogPosition position) {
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
     * @return true if the file was deleted, false if it did not exist
     */
    public boolean delete() {
        lock.writeLock().lock();
        try {
            boolean deleted = Files.deleteIfExists(cursorFilePath);
            if (deleted) {
                logger.debug("Deleted cursor file: {}", cursorFilePath);
            }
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
        flushToDisk();
        if (ownsExecutor) {
            executorService.close();
            logger.debug("LogstashCursorStorage ExecutorService shut down.");
        }
    }

    public void flush() {
        flushToDisk();
    }

    private void flushPending() {
        EventLogPosition position = pendingPosition.getAndSet(null);
        if (position == null) {
            return;
        }
        try {
            retryStrategy.execute(() -> {
                doSavePosition(position);
                return null;
            }, closed::get);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            // Restore only if no newer position was set; a newer position takes priority
            pendingPosition.compareAndSet(null, position);
        } catch (Exception e) {
            // Restore only if no newer position was set; a newer position takes priority
            pendingPosition.compareAndSet(null, position);
            logger.warn("Failed to flush cursor position to disk: {}", e.getMessage());
        }
    }

    private void flushToDisk() {
        EventLogPosition position = pendingPosition.getAndSet(null);
        if (position == null) {
            return;
        }
        try {
            doSavePosition(position);
        } catch (Exception e) {
            // Restore only if no newer position was set; a newer position takes priority
            pendingPosition.compareAndSet(null, position);
            logger.warn("Failed to flush cursor position: {}", e.getMessage());
        }
    }

    /**
     * Internal record for JSON serialization of cursor data.
     */
    record CursorDocument(String fileName, long endPosition, long lgfEndPosition, long id) {}
}
