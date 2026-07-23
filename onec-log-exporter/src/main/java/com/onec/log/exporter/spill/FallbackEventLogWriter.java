package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.onec.log.core.exception.StorageException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Decorator over {@link EventLogWriter} providing graceful degradation via disk spill.
 *
 * <p>When the primary storage writer fails with {@link RetryExhaustedException} or
 * {@link CircuitBreakerOpenException}, this decorator transparently redirects the batch
 * to a {@link DiskSpillWriter} instead of losing the data. A {@link SpillReplayService}
 * runs in the background to replay spilled data when storage recovers.
 *
 * <p>If the primary writer also implements {@link EventLogPositionReader}, position
 * reading is delegated to it.
 *
 * @see DiskSpillWriter
 * @see SpillReplayService
 */
public final class FallbackEventLogWriter implements EventLogWriter, EventLogPositionReader,
        EventLogPositionWriter {

    private final Logger logger;
    private final EventLogWriter primaryWriter;
    private final @Nullable EventLogPositionReader positionReader;
    private final @Nullable EventLogPositionWriter positionWriter;
    private final DiskSpillWriter spillWriter;
    private final SpillReplayService replayService;
    private final @Nullable ExportMetrics metrics;
    private final @Nullable String destination;
    /** Guards {@link #close()} against repeat entry — see the javadoc there. */
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * Creates a new fallback writer wrapping the primary storage.
     *
     * @param primaryWriter  the primary storage writer
     * @param spillWriter    the disk spill writer for buffering on failure
     * @param replayService  the service replaying spilled data
     */
    public FallbackEventLogWriter(EventLogWriter primaryWriter,
                                  DiskSpillWriter spillWriter,
                                  SpillReplayService replayService) {
        this(primaryWriter, spillWriter, replayService, null, null, null);
    }

    /**
     * Creates a new fallback writer wrapping the primary storage with metrics.
     *
     * @param primaryWriter  the primary storage writer
     * @param spillWriter    the disk spill writer for buffering on failure
     * @param replayService  the service replaying spilled data
     * @param metrics        export metrics for recording lost events; may be null
     * @param destination    storage backend name for metrics tagging; may be null
     */
    public FallbackEventLogWriter(EventLogWriter primaryWriter,
                                  DiskSpillWriter spillWriter,
                                  SpillReplayService replayService,
                                  @Nullable ExportMetrics metrics,
                                  @Nullable String destination) {
        this(primaryWriter, spillWriter, replayService, metrics, destination, null);
    }

    /**
     * Creates a new fallback writer wrapping the primary storage with metrics and logger.
     *
     * @param primaryWriter  the primary storage writer
     * @param spillWriter    the disk spill writer for buffering on failure
     * @param replayService  the service replaying spilled data
     * @param metrics        export metrics for recording lost events; may be null
     * @param destination    storage backend name for metrics tagging; may be null
     * @param logger         logger to use; if null, a default logger is created
     */
    public FallbackEventLogWriter(EventLogWriter primaryWriter,
                                  DiskSpillWriter spillWriter,
                                  SpillReplayService replayService,
                                  @Nullable ExportMetrics metrics,
                                  @Nullable String destination,
                                  @Nullable Logger logger) {
        this.primaryWriter = Objects.requireNonNull(primaryWriter, "primaryWriter must not be null");
        this.spillWriter = Objects.requireNonNull(spillWriter, "spillWriter must not be null");
        this.replayService = Objects.requireNonNull(replayService, "replayService must not be null");
        this.positionReader = primaryWriter instanceof EventLogPositionReader reader ? reader : null;
        this.positionWriter = primaryWriter instanceof EventLogPositionWriter pw ? pw : null;
        this.metrics = metrics;
        this.destination = destination;
        this.logger = logger != null ? logger : LoggerFactory.getLogger(FallbackEventLogWriter.class);
    }

    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
        CompletableFuture<Void> future;
        try {
            future = primaryWriter.writeEventLogDataAsync(entities);
        } catch (Exception e) {
            handleWriteFailure(entities, e);
            return CompletableFuture.completedFuture(null); // unreachable — handleWriteFailure always throws
        }
        return future.exceptionally(throwable -> {
            handleWriteFailure(entities, throwable);
            return null; // unreachable — handleWriteFailure always throws
        });
    }

    @Override
    public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        if (positionReader != null) {
            return positionReader.readEventLogPositionAsync();
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
        // Forward the gap-free watermark to the primary writer — this is the only path that persists
        // the cursor to storage. It is RPO-safe because the watermark never includes spilled batches:
        // the exporter holds back their dispatch sequence (see SpillWatermarkCoordinator) until the
        // SpillReplayService replays the file, so no position past un-replayed spill is ever passed here.
        if (positionWriter != null) {
            return positionWriter.saveEventLogPositionAsync(position);
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Attaches the per-session {@link SpillWatermarkCoordinator} to the replay service so replayed
     * (and evicted) spill files advance the cursor watermark. See {@code docs/design/spill-rpo.md}.
     *
     * @param coordinator the coordinator, or {@code null} to detach
     */
    public void attachSpillCoordinator(@Nullable SpillWatermarkCoordinator coordinator) {
        replayService.setSpillWatermarkCoordinator(coordinator);
    }

    /**
     * Closes the replay service, the spill writer and the primary writer, aggregating failures.
     * Idempotent: repeat calls return immediately.
     *
     * <p>The guard brings this decorator to the same invariant as the storages it wraps
     * ({@code ClickHouseStorage}, {@code AbstractHttpStorage} and the others all guard their
     * {@code close()}). It does not fix a reachable defect today — every delegate below is
     * already idempotent on its own — but with spill enabled by default this decorator is the
     * outermost writer, so a non-idempotent resource added here later would break silently.
     *
     * <p>Unlike the storages, nothing is lost by not re-running a partially failed close: the
     * chain below already attempts every delegate and aggregates the failures, so each delegate
     * has had its {@code close()} either way.
     */
    @Override
    public void close() throws Exception {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        Exception first = null;

        try {
            replayService.close();
        } catch (Exception e) {
            first = e;
        }

        try {
            spillWriter.close();
        } catch (Exception e) {
            if (first != null) {
                first.addSuppressed(e);
            } else {
                first = e;
            }
        }

        try {
            primaryWriter.close();
        } catch (Exception e) {
            if (first != null) {
                first.addSuppressed(e);
            } else {
                first = e;
            }
        }

        if (first != null) {
            throw first;
        }
    }

    /**
     * Returns the primary writer being decorated.
     *
     * @return the primary event log writer
     */
    public EventLogWriter getPrimaryWriter() {
        return primaryWriter;
    }

    private void handleWriteFailure(List<EventLogItem> entities, Throwable throwable) {
        Throwable cause = throwable;
        if (cause instanceof CompletionException ce && ce.getCause() != null) {
            cause = ce.getCause();
        }
        if (cause instanceof ExecutionException ee && ee.getCause() != null) {
            cause = ee.getCause();
        }
        if (isRetriable(cause)) {
            Path spillFile = trySpillToDisk(entities, cause);
            if (spillFile != null) {
                throw new SpilledToBufferException(entities.size(), cause, spillFile);
            }
            recordLostItems(entities.size());
            // Non-retryable: storage write AND disk spill both failed terminally. The
            // exporter's retry layer must not re-attempt this batch — retrying would
            // re-run the already-failing primary write with backoff (throughput collapse
            // during an outage) and re-count the same lost items on every attempt.
            throw new RetryExhaustedException("Storage write failed and spill to disk also failed, "
                    + entities.size() + " items lost", cause);
        } else {
            logger.error("Write failed with non-retriable error, {} items lost", entities.size(), cause);
            recordLostItems(entities.size());
            // Terminal: the cause is non-retriable, so re-throwing the original exception would
            // let the retry layer (which only treats RetryExhaustedException / CircuitBreakerOpen /
            // SpilledToBuffer as non-retryable) re-attempt the batch and re-count the same lost
            // items on every attempt. Surface it as RetryExhaustedException — symmetric with the
            // spill-fail branch above — so the retry layer stops immediately after one accounting.
            throw new RetryExhaustedException("Non-retriable write failure, "
                    + entities.size() + " items lost", cause);
        }
    }

    private static boolean isRetriable(Throwable cause) {
        return cause instanceof RetryExhaustedException
                || cause instanceof CircuitBreakerOpenException
                || cause instanceof StorageException;
    }

    private void recordLostItems(int count) {
        if (metrics != null && destination != null) {
            metrics.recordLostItems(destination, count);
        }
    }

    private @Nullable Path trySpillToDisk(List<EventLogItem> entities, Throwable cause) {
        MdcContextManager.setPhase("spill");
        try {
            Path spillFile = spillWriter.write(entities);
            logger.warn("Spilled {} items to disk due to storage failure: {}",
                    entities.size(), cause.getMessage());
            return spillFile;
        } catch (SpillBufferFullException e) {
            logger.error("Spill buffer full — dropping {} items (storage failure: {})",
                    e.getDroppedCount(), cause.getMessage());
            return null;
        } catch (IOException e) {
            logger.error("Failed to spill {} items to disk, data lost: {}",
                    entities.size(), e.getMessage(), e);
            return null;
        } finally {
            MdcContextManager.clearPhase();
        }
    }
}
