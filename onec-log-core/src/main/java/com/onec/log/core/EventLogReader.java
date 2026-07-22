package com.onec.log.core;

import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Reads 1C:Enterprise event log items from binary log files (.lgp).
 *
 * <p>Implementations provide sequential access to event log entries with support
 * for cancellation. The reader maintains internal position state for resumable reads.
 *
 * <p>This interface extends {@link AutoCloseable} to ensure proper resource cleanup
 * of file handles and other system resources.
 *
 * @see EventLogItem
 * @see CancellationToken
 */
public interface EventLogReader extends AutoCloseable {

    /**
     * Reads the next event log item from the current position.
     *
     * <p>This method blocks until an event is available, cancellation is requested,
     * or (in archive mode) the end of the log is reached.
     *
     * @param cancellationToken token to signal read cancellation; must not be null
     * @return the next event log item, or {@code null} if no more events are available
     *         (in archive mode) or cancellation was requested
     * @throws com.onec.log.core.exception.EventLogReaderTimeoutException if the read times out waiting for new events
     *         (in live mode only)
     */
    @Nullable EventLogItem readNextEventLogItem(@NotNull CancellationToken cancellationToken);

    /**
     * Returns the name of the currently active .lgp file being read.
     *
     * @return the current .lgp file name, or {@code null} if no file is currently open
     */
    @Nullable String getLgpFileName();
}
