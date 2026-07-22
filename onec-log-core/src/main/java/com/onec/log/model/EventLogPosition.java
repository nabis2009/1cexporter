package com.onec.log.model;

import lombok.Value;
import org.jetbrains.annotations.NotNull;

/**
 * Cursor position within a 1C:Enterprise event log, used for crash recovery.
 *
 * <p>Persisted by {@link com.onec.log.core.EventLogWriter} after each successful write
 * to enable resumable reads on restart.
 *
 * @param fileName       the name of the .lgp file being read
 * @param endPosition    byte offset within the .lgp file after the last read event
 * @param lgfEndPosition byte offset within the corresponding .lgf dictionary file
 * @param id             sequence number of the last processed event
 * @see com.onec.log.core.EventLogPositionReader
 */
@Value
public class EventLogPosition {
    @NotNull String fileName;
    long endPosition;
    long lgfEndPosition;
    long id;
}
