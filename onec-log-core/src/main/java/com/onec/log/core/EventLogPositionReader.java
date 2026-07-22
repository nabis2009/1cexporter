package com.onec.log.core;

import com.onec.log.model.EventLogPosition;
import java.util.concurrent.CompletableFuture;

/**
 * Reads the last persisted cursor position from the storage backend.
 *
 * <p>This interface is typically implemented by {@link EventLogWriter} implementations
 * to support crash recovery by reading the position where the last successful export ended.
 *
 * @see EventLogPosition
 * @see EventLogWriter
 */
public interface EventLogPositionReader {

    /**
     * Reads the last persisted event log cursor position asynchronously.
     *
     * <p>The position identifies the exact byte offset in the source .lgp file
     * where reading should resume after a restart.
     *
     * @return a future containing the last cursor position, or {@code null} if no
     *         previous position exists (first run)
     * @throws com.onec.log.core.exception.StorageException if reading the position fails
     */
    CompletableFuture<EventLogPosition> readEventLogPositionAsync();
}
