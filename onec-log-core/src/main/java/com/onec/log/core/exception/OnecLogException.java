package com.onec.log.core.exception;

/**
 * Base exception for all 1C:Enterprise log processing errors.
 */
public class OnecLogException extends RuntimeException {

    public OnecLogException(String message) {
        super(message);
    }

    public OnecLogException(String message, Throwable cause) {
        super(message, cause);
    }
}
