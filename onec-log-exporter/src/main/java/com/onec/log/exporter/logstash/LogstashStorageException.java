package com.onec.log.exporter.logstash;

import com.onec.log.core.exception.StorageException;

/**
 * Exception thrown when an error occurs during Logstash storage operations.
 */
@SuppressWarnings("java:S110")
public class LogstashStorageException extends StorageException {

    public LogstashStorageException(String message) {
        super(message);
    }

    public LogstashStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
