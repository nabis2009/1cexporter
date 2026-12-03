package com.onec.log.exporter.file;

import java.util.Locale;

/**
 * Supported file export formats.
 */
public enum FileExportFormat {

    JSON(".json"),
    CSV(".csv"),
    LOG(".log");

    private final String extension;

    FileExportFormat(String extension) {
        this.extension = extension;
    }

    public String extension() {
        return extension;
    }

    public static FileExportFormat fromString(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("File export format name must not be null or empty");
        }
        try {
            return FileExportFormat.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown file export format: " + name, e);
        }
    }
}
