package com.onec.log.core.exception;

/**
 * Thrown when an error occurs while accessing or writing to the storage.
 */
public class StorageException extends OnecLogException {

    public StorageException(String message) {
        super(message);
    }

    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
