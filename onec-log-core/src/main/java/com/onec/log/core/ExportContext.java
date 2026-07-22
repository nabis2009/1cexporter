package com.onec.log.core;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable context for a single export session.
 *
 * <p>Carries correlation data used for structured logging (MDC) and observability
 * throughout the producer-consumer pipeline. This record is a pure value-object
 * with no dependency on SLF4J or any logging framework.
 *
 * @param exporterId   unique identifier of the exporter instance
 * @param databaseName 1C information base database name
 * @param lgpFile      current .lgp file being read; may be null initially
 * @param storageType  target storage backend type
 */
public record ExportContext(
        @NotNull String exporterId,
        @NotNull String databaseName,
        @Nullable String lgpFile,
        @NotNull StorageType storageType
) {
    public ExportContext {
        Objects.requireNonNull(exporterId, "exporterId must not be null");
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        Objects.requireNonNull(storageType, "storageType must not be null");
    }

    /**
     * Returns a new context with the updated lgp file name.
     *
     * @param newLgpFile the new .lgp file name
     * @return new context with updated lgpFile
     */
    public ExportContext withLgpFile(@Nullable String newLgpFile) {
        return new ExportContext(exporterId, databaseName, newLgpFile, storageType);
    }
}
