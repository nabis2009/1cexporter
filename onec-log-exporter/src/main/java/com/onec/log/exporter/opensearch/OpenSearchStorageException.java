package com.onec.log.exporter.opensearch;

import com.onec.log.core.exception.StorageException;

/**
 * Exception thrown when OpenSearch storage operations fail.
 */
@SuppressWarnings("java:S110")
public class OpenSearchStorageException extends StorageException {

    public OpenSearchStorageException(String message) {
        super(message);
    }

    public OpenSearchStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
