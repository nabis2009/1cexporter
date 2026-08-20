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

    /**
     * Whether each batch is forced to the device before the write completes.
     *
     * <p>Defaults to {@code true} because the cursor is not optional about it: it is written through
     * {@code RandomAccessFile("rwd")}, synchronously. Without a matching fsync on the data the cursor
     * can outrun events that never left the page cache, and a power loss leaves a gap nothing reports —
     * File storage has no spill buffer to fall back on (it would share the failing disk).
     *
     * <p>{@code false} trades that guarantee for throughput; the loss is announced once at startup.
     */
    private boolean fsync = true;
}
