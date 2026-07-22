package com.onec.log.core;

import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Writes 1C:Enterprise event log items to a target storage backend.
 *
 * <p>Implementations must provide at-least-once delivery semantics and persist
 * the cursor position after each successful write for crash recovery.
 *
 * <p>Supported storage backends include ClickHouse, Elasticsearch, and custom implementations.
 *
 * <p>This interface extends {@link AutoCloseable} to ensure proper cleanup of
 * database connections and other resources.
 *
 * @see EventLogItem
 * @see EventLogPositionReader
 */
public interface EventLogWriter extends AutoCloseable {

    /**
     * Writes a batch of event log items to the storage backend asynchronously.
     *
     * <p>The implementation must persist the cursor position (derived from the last item
     * in the batch) after successful write to enable crash recovery.
     *
     * <p>Implementations should use batch/bulk APIs for optimal throughput.
     *
     * @param entities the list of events to write; must not be null or empty
     * @return a future that completes when the write operation finishes
     * @throws com.onec.log.core.exception.StorageException if the write fails
     */
    CompletableFuture<Void> writeEventLogDataAsync(@NotNull List<EventLogItem> entities);
}
