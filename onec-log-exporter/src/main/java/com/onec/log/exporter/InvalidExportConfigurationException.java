package com.onec.log.exporter;

/**
 * Thrown when the exporter configuration is invalid.
 */
public class InvalidExportConfigurationException extends EventLogExporterException {
    public InvalidExportConfigurationException(String message) {
        super(message);
    }
}
