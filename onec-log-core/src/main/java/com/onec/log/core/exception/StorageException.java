package com.onec.log.core.exception;

/**
 * Thrown when an error occurs while accessing or writing to the storage.
 *
 * <p>{@code retryable} governs only whether the failure should drive retries and count
 * against the circuit breaker's health — NOT whether the batch may be spilled. A
 * non-retryable failure (e.g. an HTTP 4xx client error) must still be spilled when spill
 * is enabled; it just must not hammer the live path or open the breaker. Default is
 * {@code true} (transient/retryable).
 */
public class StorageException extends OnecLogException {

    private final boolean retryable;

    public StorageException(String message) {
        this(message, null, true);
    }

    public StorageException(String message, Throwable cause) {
        this(message, cause, true);
    }

    public StorageException(String message, boolean retryable) {
        this(message, null, retryable);
    }

    public StorageException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    /** @return {@code false} for permanent client errors that must not be retried or counted as backend failures. */
    public boolean isRetryable() {
        return retryable;
    }
}
