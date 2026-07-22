package com.onec.log.exporter.file;

import com.onec.log.core.exception.StorageException;

/**
 * Exception thrown when an error occurs during file storage operations.
 */
@SuppressWarnings("java:S110")
public class FileStorageException extends StorageException {

    public FileStorageException(String message) {
        super(message);
    }

    public FileStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
