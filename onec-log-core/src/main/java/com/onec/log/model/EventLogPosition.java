package com.onec.log.model;

import lombok.Value;
import org.jetbrains.annotations.NotNull;

/**
 * Cursor position within a 1C:Enterprise event log, used for crash recovery.
 *
 * <p>Persisted by {@link com.onec.log.core.EventLogWriter} after each successful write
 * to enable resumable reads on restart.
 *
 * @see com.onec.log.core.EventLogPositionReader
 */
@Value
public class EventLogPosition {
    /** Name of the .lgp file being read. */
    @NotNull String fileName;
    /** Byte offset within the .lgp file after the last read event. */
    long endPosition;
    /** Byte offset within the corresponding .lgf dictionary file. */
    long lgfEndPosition;
    /** Sequence number of the last processed event. */
    long id;
}
