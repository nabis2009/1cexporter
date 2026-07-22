package com.onec.log.exporter;

/**
 * Thrown when there is an error connecting to external resources (Reader or Writer).
 */
public class ExportConnectionException extends EventLogExporterException {
    public ExportConnectionException(String message) {
        super(message);
    }

    public ExportConnectionException(String message, Throwable cause) {
        super(message, cause);
    }
}
