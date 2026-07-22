package com.onec.log.core.exception;

/**
 * Thrown when an error occurs while parsing the log file format.
 */
public class LogParseException extends OnecLogException {

    public LogParseException(String message) {
        super(message);
    }

    public LogParseException(String message, Throwable cause) {
        super(message, cause);
    }
}
