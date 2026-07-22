package com.onec.log.exporter;

public class EventLogExporterException extends RuntimeException {
    public EventLogExporterException(String message) {
        super(message);
    }

    public EventLogExporterException(String message, Throwable cause) {
        super(message, cause);
    }

    public EventLogExporterException(Throwable cause) {
        super(cause);
    }
}
