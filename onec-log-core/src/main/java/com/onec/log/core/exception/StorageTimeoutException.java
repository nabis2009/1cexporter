package com.onec.log.core.exception;

/**
 * Thrown when a storage backend operation exceeds the allowed time limit.
 *
 * <p>This exception indicates a timeout during query execution or data retrieval.
 * Unlike {@link StorageUnavailableException} (transient connectivity issues),
 * this specifically signals that the operation started but did not complete in time.
 */
@SuppressWarnings("java:S110") // Hierarchy depth is intentional: each level adds semantic meaning
public class StorageTimeoutException extends StorageException {

    public StorageTimeoutException(String message) {
        super(message);
    }

    public StorageTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
