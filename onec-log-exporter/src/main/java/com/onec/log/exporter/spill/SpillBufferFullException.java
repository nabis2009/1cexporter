package com.onec.log.exporter.spill;

import java.io.IOException;

/**
 * Signals that a write to the disk spill buffer was rejected because the buffer
 * is full or the batch would exceed the configured size limit.
 *
 * <p>This is a hard drop: the items were neither written to primary storage nor
 * persisted to disk. Callers must treat this as data loss.
 */
public final class SpillBufferFullException extends IOException {

    private static final long serialVersionUID = 1L;

    private final int droppedCount;

    /**
     * Creates a new exception describing how many items were dropped.
     *
     * @param droppedCount the number of items that were lost
     * @param message      human-readable description
     */
    public SpillBufferFullException(int droppedCount, String message) {
        super(message);
        this.droppedCount = droppedCount;
    }

    /** {@return number of items that were dropped} */
    public int getDroppedCount() {
        return droppedCount;
    }
}
