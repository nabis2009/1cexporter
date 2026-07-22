package com.onec.log.exporter.elasticsearch;

import com.onec.log.core.exception.StorageException;

/**
 * Exception thrown when Elasticsearch storage operations fail.
 */
@SuppressWarnings("java:S110")
public class ElasticSearchStorageException extends StorageException {
    public ElasticSearchStorageException(String message) {
        super(message);
    }

    public ElasticSearchStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
