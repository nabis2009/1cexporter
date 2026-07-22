package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.Nullable;
import com.onec.log.exporter.MdcContextManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Periodically replays spilled event log batches back to the primary storage.
 *
 * <p>This service checks the spill directory at a configurable interval and attempts
 * to replay files in creation order. Files are only deleted after successful replay
 * to the primary writer. If the storage circuit breaker is OPEN, replay is skipped
 * to avoid unnecessary load on an already failing storage backend.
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
    private final long ttlHours;
    private final boolean evictionEnabled;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService virtualExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean replayInProgress = new AtomicBoolean(false);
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
        this.spillWriter = Objects.requireNonNull(spillWriter, "spillWriter must not be null");
        this.primaryWriter = Objects.requireNonNull(primaryWriter, "primaryWriter must not be null");
        this.storageStateSupplier = Objects.requireNonNull(storageStateSupplier, "storageStateSupplier must not be null");
        this.destination = Objects.requireNonNull(destination, "destination must not be null");
        this.metrics = metrics;
        this.ttlHours = ttlHours;
        this.evictionEnabled = evictionEnabled;
        this.logger = logger != null ? logger : LoggerFactory.getLogger(SpillReplayService.class);

        if (replayIntervalSec <= 0) {
            throw new IllegalArgumentException("replayIntervalSec must be > 0");
        }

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
            spillWriter.recalculateSize();
            List<Path> spillFiles = spillWriter.listSpillFiles();
            if (spillFiles.isEmpty()) {
                return;
            }

            if (isStorageUnavailable()) {
                logger.debug("Storage circuit breaker is OPEN for {}, skipping spill replay of {} files",
                        destination, spillFiles.size());
                return;
            }

            logger.info("Starting spill replay for {}: {} files pending", destination, spillFiles.size());

            for (Path spillFile : spillFiles) {
                if (closed.get() || isStorageUnavailable()) {
                    break;
                }
                replayFile(spillFile);
            }

        } catch (IOException e) {
            logger.warn("Failed to list spill files for {}: {}", destination, e.getMessage());
        } finally {
            runCleanup();
            reconcileEvictedSpills();
            replayInProgress.set(false);
            MdcContextManager.clearPhase();
            MdcContextManager.clearStorageType();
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
     * evicted (TTL/size) — its data is lost. Account it and advance the watermark past it so a single
     * evicted batch cannot freeze the cursor forever.
     */
    private void reconcileEvictedSpills() {
        SpillWatermarkCoordinator coordinator = coordinatorRef.get();
        if (coordinator == null || coordinator.pendingCount() == 0) {
            return;
        }
        try {
            Set<Path> alive = new HashSet<>(spillWriter.listSpillFiles());
            coordinator.reconcileEvicted(alive);
        } catch (IOException e) {
            logger.debug("Could not list spill files to reconcile evictions for {}: {}",
                    destination, e.getMessage());
        }
    }

    private void runCleanup() {
        if (ttlHours <= 0 && !evictionEnabled) {
            return;
        }
        DiskSpillWriter.CleanupResult result = spillWriter.cleanup(ttlHours, evictionEnabled);
        if (result.hasDeleted()) {
            logger.info("Spill cleanup for {}: deletedByTtl={}, deletedByEviction={}, freedBytes={}",
                    destination, result.deletedByTtl(), result.deletedByEviction(), result.freedBytes());
            if (metrics != null) {
                metrics.recordSpillEvicted(destination, result.deletedByTtl(), result.deletedByEviction());
            }
        }
    }

    private void replayFile(Path spillFile) {
        long start = System.currentTimeMillis();
        try {
            List<EventLogItem> items = spillWriter.read(spillFile);
            if (items.isEmpty()) {
                spillWriter.delete(spillFile);
                return;
            }

            primaryWriter.writeEventLogDataAsync(items).get();
            spillWriter.delete(spillFile);

            // Confirm the batch's dispatch sequence so the durable cursor may now advance past it
            // (it was held back while the data was only on the local spill disk). No-op if no
            // coordinator is attached or the file is left over from a previous process.
            SpillWatermarkCoordinator coordinator = coordinatorRef.get();
            if (coordinator != null) {
                coordinator.onReplayed(spillFile);
            }

            if (metrics != null) {
                metrics.recordSpillReplayed(destination, items.size());
                metrics.recordSpillReplayDuration(destination, System.currentTimeMillis() - start);
            }
            logger.debug("Replayed {} items from {} for {}", items.size(), spillFile.getFileName(), destination);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            logger.warn("Spill replay interrupted for {}", destination);
        } catch (Exception e) {
            logger.warn("Failed to replay spill file {} for {}: {}",
                    spillFile.getFileName(), destination, e.getMessage());
        }
    }

    private boolean isStorageUnavailable() {
        return storageStateSupplier.get() == CircuitBreaker.State.OPEN;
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
