package com.onec.log.exporter.victorialogs;

import com.onec.log.core.exception.StorageException;

/**
 * Exception thrown when an error occurs during VictoriaLogs storage operations.
 */
@SuppressWarnings("java:S110")
public class VictoriaLogsStorageException extends StorageException {

    public VictoriaLogsStorageException(String message) {
        super(message);
    }

    public VictoriaLogsStorageException(String message, Throwable cause) {
        super(message, cause);
    }

    public VictoriaLogsStorageException(String message, boolean retryable) {
        super(message, retryable);
    }
}
