package com.onec.log.exporter.clickhouse;

import com.onec.log.core.exception.StorageException;

/**
 * Exception thrown when ClickHouse storage operations fail.
 */
@SuppressWarnings("java:S110")
public class ClickHouseStorageException extends StorageException {
    public ClickHouseStorageException(String message) {
        super(message);
    }

    public ClickHouseStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
