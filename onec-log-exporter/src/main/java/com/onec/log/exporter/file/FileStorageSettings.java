package com.onec.log.exporter.file;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/**
 * Configuration settings for file-based storage.
 */
@Getter
@Setter
@NoArgsConstructor
public class FileStorageSettings {

    private Path outputDirectory;
    private FileExportFormat format = FileExportFormat.JSON;
    private long maxFileSizeMb = 100;
    private boolean rotationEnabled = true;
    private String databaseName = "";

    /**
     * Per-exporter isolation discriminator (see {@code ExporterKey#storageQualifier()}); when present it
     * is woven into the output file name so several info bases sharing a {@code databaseName} do not mix
     * their events in one directory. {@code null} keeps the legacy {@code <db>-events-<ts>} naming.
     */
    private @Nullable String storageQualifier;
}
