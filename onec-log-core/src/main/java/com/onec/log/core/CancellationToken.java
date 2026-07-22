package com.onec.log.core;

/**
 * Provides a mechanism to signal cancellation of long-running operations.
 *
 * <p>Implementations typically wrap an {@link java.util.concurrent.atomic.AtomicBoolean}
 * or similar thread-safe flag to enable cooperative cancellation.
 *
 * <p>Example usage with lambda:
 * <pre>{@code
 * AtomicBoolean cancelled = new AtomicBoolean(false);
 * CancellationToken token = cancelled::get;
 *
 * // Cancel the operation
 * cancelled.set(true);
 * }</pre>
 *
 * @see EventLogReader#readNextEventLogItem(CancellationToken)
 */
@FunctionalInterface
public interface CancellationToken {

    /**
     * A no-op cancellation token that never signals cancellation.
     *
     * <p>Use this constant when cancellation is not needed but the API requires a token.
     */
    CancellationToken NONE = () -> false;

    /**
     * Checks whether cancellation has been requested.
     *
     * <p>Long-running operations should periodically check this method
     * and gracefully terminate when it returns {@code true}.
     *
     * @return {@code true} if cancellation was requested, {@code false} otherwise
     */
    boolean isCancellationRequested();
}
