package com.onec.log.exporter.loki;

import com.onec.log.core.exception.StorageException;

/**
 * Exception thrown when an error occurs during Loki storage operations.
 */
@SuppressWarnings("java:S110")
public class LokiStorageException extends StorageException {

    public LokiStorageException(String message) {
        super(message);
    }

    public LokiStorageException(String message, Throwable cause) {
        super(message, cause);
    }

    public LokiStorageException(String message, boolean retryable) {
        super(message, retryable);
    }
}
