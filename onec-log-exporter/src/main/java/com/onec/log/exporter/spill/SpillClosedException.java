package com.onec.log.exporter.spill;

/**
 * Signals that a write was rejected because the spill buffer is already closed.
 *
 * <p>Like {@link SpillBufferFullException} this is a hard drop — the batch reached neither primary
 * storage nor disk — and the caller owns it as a terminal loss.
 *
 * <p>Exists as a distinct type so callers can say so in the log without guessing. Catching plain
 * {@link IllegalStateException} would also swallow any unrelated one thrown from deeper inside
 * {@link DiskSpillWriter#write} — a Micrometer failure, a future implementation's own state check —
 * and report it under the wrong cause. Keeping {@code IllegalStateException} as the supertype
 * preserves the conventional use-after-close contract for anyone catching that instead.
 *
 * @see DiskSpillWriter#write(java.util.List)
 */
public final class SpillClosedException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /**
     * @param destination storage backend name, so the message identifies which buffer was closed
     */
    public SpillClosedException(String destination) {
        super("Spill buffer for " + destination + " is already closed");
    }
}
