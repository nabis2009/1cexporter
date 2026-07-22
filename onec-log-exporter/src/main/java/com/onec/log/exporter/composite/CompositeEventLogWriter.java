package com.onec.log.exporter.composite;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Fan-out writer that delegates writes to multiple child {@link EventLogWriter}s in parallel.
 *
 * <p>Each child writer is expected to be a {@link com.onec.log.exporter.spill.FallbackEventLogWriter}
 * that independently handles failures (spill to disk), so this composite simply fans out the batch
 * to all children without additional error handling.
 *
 * <p>For position reading, returns the <b>minimum</b> position (by {@link EventLogPosition#getId()})
 * across all children that implement {@link EventLogPositionReader}. This is conservative — on restart,
 * events may be re-read for backends that are ahead, but no data is lost.
 *
 * @see EventLogWriter
 * @see EventLogPositionReader
 */
public final class CompositeEventLogWriter implements EventLogWriter, EventLogPositionReader,
        EventLogPositionWriter {

    private final List<EventLogWriter> writers;
    private final List<EventLogPositionReader> positionReaders;
    private final List<EventLogPositionWriter> positionWriters;

    /**
     * Creates a composite writer that fans out to the given child writers.
     *
     * @param writers child writers; must not be null or empty
     * @throws IllegalArgumentException if writers is empty
     */
    public CompositeEventLogWriter(List<EventLogWriter> writers) {
        Objects.requireNonNull(writers, "writers must not be null");
        if (writers.isEmpty()) {
            throw new IllegalArgumentException("writers must not be empty");
        }
        this.writers = List.copyOf(writers);
        this.positionReaders = this.writers.stream()
                .filter(EventLogPositionReader.class::isInstance)
                .map(EventLogPositionReader.class::cast)
                .toList();
        this.positionWriters = this.writers.stream()
                .filter(EventLogPositionWriter.class::isInstance)
                .map(EventLogPositionWriter.class::cast)
                .toList();
    }

    /**
     * Fans out the batch to all child writers in parallel.
     *
     * <p><b>Important:</b> child writers <b>must</b> handle errors internally (e.g. via
     * {@link com.onec.log.exporter.spill.FallbackEventLogWriter}). If a child writer propagates
     * an exception, the returned future completes exceptionally while other writes continue,
     * which may cause partial duplicates on retry by the caller.
     */
    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(@NotNull List<EventLogItem> entities) {
        CompletableFuture<?>[] futures = writers.stream()
                .map(w -> w.writeEventLogDataAsync(entities))
                .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(futures);
    }

    @SuppressWarnings("unchecked")
    @Override
    public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        if (positionReaders.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        CompletableFuture<EventLogPosition>[] futures = positionReaders.stream()
                .map(EventLogPositionReader::readEventLogPositionAsync)
                .toArray(CompletableFuture[]::new);

        return CompletableFuture.allOf(futures)
                .thenApply(_ -> {
                    EventLogPosition min = null;
                    for (CompletableFuture<EventLogPosition> f : futures) {
                        EventLogPosition pos = f.join();
                        if (pos == null) {
                            // No position means first run for this backend — must start from beginning
                            return null;
                        }
                        if (min == null || pos.getId() < min.getId()) {
                            min = pos;
                        }
                    }
                    return min;
                });
    }

    /**
     * Fans out the gap-free watermark to every child that supports explicit cursor persistence.
     * Each child persists independently; resume uses the conservative minimum across children
     * (see {@link #readEventLogPositionAsync()}), so a slower child never causes data loss.
     */
    @Override
    public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
        if (positionWriters.isEmpty() || position == null) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<?>[] futures = positionWriters.stream()
                .map(w -> w.saveEventLogPositionAsync(position))
                .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(futures);
    }

    @Override
    public void close() throws Exception {
        Exception first = null;
        for (EventLogWriter writer : writers) {
            try {
                writer.close();
            } catch (Exception e) {
                if (first == null) {
                    first = e;
                } else {
                    first.addSuppressed(e);
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    /**
     * Returns the child writers for resolution purposes (e.g., {@code StorageDestinationResolver}).
     *
     * @return unmodifiable list of child writers
     */
    public List<EventLogWriter> getWriters() {
        return writers;
    }
}
