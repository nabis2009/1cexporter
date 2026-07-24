package com.onec.log.core;

/**
 * Admission control for a live exporter's active (backlog-draining) work.
 *
 * <p>Turns {@code max-concurrent-exporters} from a lifetime slot lease into a fair throttle:
 * an exporter holds a slot only while it is actively reading a backlog, and releases it when it
 * catches up to the live tail (goes idle). This lets every configured infobase make progress even
 * when there are more of them than slots — instead of the first N holding their slots forever and
 * the rest starving.
 *
 * <p>Contract:
 * <ul>
 *   <li>{@link #acquire(CancellationToken)} is called on an idle&rarr;busy transition; it blocks
 *       until a slot is granted (back-pressure) and returns {@code true}, or returns {@code false}
 *       if cancellation is requested while waiting.</li>
 *   <li>{@link #release()} is called on a busy&rarr;idle transition and in the session's finally
 *       block; it is idempotent — releasing when no slot is held is a no-op.</li>
 * </ul>
 *
 * <p>Implementations must be safe to call from the exporter's read thread. {@link #UNLIMITED} is the
 * default used by the CLI, tests and standalone use, where no throttling applies.
 */
public interface WorkAdmission {

    /** No throttling: always admitted, release is a no-op. */
    WorkAdmission UNLIMITED = new WorkAdmission() {
        @Override
        public boolean acquire(CancellationToken token) {
            return true;
        }

        @Override
        public void release() {
            // no-op
        }
    };

    /**
     * Blocks until a work slot is granted.
     *
     * @param token cancellation token; if it signals while waiting, the method returns {@code false}
     * @return {@code true} if a slot was granted, {@code false} if cancelled while waiting
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    boolean acquire(CancellationToken token) throws InterruptedException;

    /** Releases the currently held work slot. Idempotent: a no-op if no slot is held. */
    void release();
}
