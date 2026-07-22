package com.onec.log.core.exception;

/**
 * Thrown when a required log file (LGF/LGP) or list file (LST) is not found or inaccessible.
 */
public class LogFileNotFoundException extends OnecLogException {

    public LogFileNotFoundException(String message) {
        super(message);
    }

    public LogFileNotFoundException(String message, Throwable cause) {
        super(message, cause);
    }
}
