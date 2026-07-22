package com.onec.log.core;

import com.onec.log.model.EventLogPosition;
import java.util.concurrent.CompletableFuture;

/**
 * Persists the cursor position explicitly, decoupled from the data write path.
 *
 * <p>Historically each {@link EventLogWriter} persisted the cursor inline inside
 * {@code writeEventLogDataAsync} (derived from the last item of the batch). Under
 * concurrent out-of-order batch writes that made the persisted cursor reflect the
 * <em>last batch to commit</em> rather than the highest contiguous committed position,
 * causing either rollback (duplicates) or advance-ahead (silent loss) on restart.
 *
 * <p>Implementations of this interface expose cursor persistence as an explicit
 * operation so the orchestrator ({@code EventLogExporter}) can drive it from a
 * gap-free watermark — persisting only positions whose entire prefix has been
 * durably handled.
 *
 * @see EventLogPositionReader
 * @see EventLogPosition
 */
public interface EventLogPositionWriter {

    /**
     * Persists the given cursor position asynchronously.
     *
     * <p>The caller guarantees the position is monotonically non-decreasing and that
     * every event up to {@link EventLogPosition#getId()} has been <em>handled</em>: written
     * to the storage, spilled to the durable disk buffer for later replay, or — after
     * exhausted retries with no spill available — recorded as lost. Lost events advance
     * the watermark deliberately: they are unrecoverable by definition, and stalling the
     * cursor on them would freeze resume progress without recovering anything.
     * Implementations must persist atomically with respect to concurrent reads in
     * {@link EventLogPositionReader#readEventLogPositionAsync()}.
     *
     * @param position the watermark position to persist; must not be null
     * @return a future that completes when the position has been durably persisted
     * @throws com.onec.log.core.exception.StorageException if persisting fails
     */
    CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position);
}
