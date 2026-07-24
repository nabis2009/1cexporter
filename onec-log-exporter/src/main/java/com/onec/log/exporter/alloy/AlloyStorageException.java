package com.onec.log.exporter.alloy;

import com.onec.log.core.exception.StorageException;

/**
 * Exception thrown when an error occurs during Alloy OTLP storage operations.
 */
@SuppressWarnings("java:S110")
public class AlloyStorageException extends StorageException {

    public AlloyStorageException(String message) {
        super(message);
    }

    public AlloyStorageException(String message, Throwable cause) {
        super(message, cause);
    }

    public AlloyStorageException(String message, boolean retryable) {
        super(message, retryable);
    }
}
