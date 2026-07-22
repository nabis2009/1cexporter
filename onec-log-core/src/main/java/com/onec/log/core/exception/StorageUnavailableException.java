package com.onec.log.core.exception;

/**
 * Thrown when a storage backend is temporarily unavailable.
 *
 * <p>This exception indicates a transient failure (e.g., circuit breaker open, connection timeout)
 * that may resolve on retry. Callers can use this to differentiate between permanent errors
 * ({@link StorageException}) and temporary unavailability.
 */
@SuppressWarnings("java:S110") // Hierarchy depth is intentional: each level adds semantic meaning
public class StorageUnavailableException extends StorageException {

    public StorageUnavailableException(String message) {
        super(message);
    }

    public StorageUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
