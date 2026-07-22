package com.onec.log.starter;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Utility methods for storage name sanitization and cursor file path resolution.
 */
public final class StorageNameUtils {

    private static final Logger log = LoggerFactory.getLogger(StorageNameUtils.class);

    private static final Pattern UNSAFE_CHARS = Pattern.compile("[^a-zA-Z0-9_-]");

    private StorageNameUtils() {
    }

    /**
     * Replaces all characters that are not alphanumeric, underscore, or hyphen with underscores.
     *
     * @param name the raw name (e.g., database name)
     * @return sanitized name safe for use in file paths
     */
    public static String sanitize(String name) {
        Objects.requireNonNull(name, "name must not be null");
        return UNSAFE_CHARS.matcher(name).replaceAll("_");
    }

    /**
     * Resolves cursor file path for a given database and storage prefix.
     *
     * @param cursorDir     configured cursor directory (nullable)
     * @param storagePrefix prefix for the cursor file (e.g., "logstash", "loki", "alloy")
     * @param databaseName  raw database name (will be sanitized)
     * @return resolved cursor file path
     */
    public static Path resolveCursorFilePath(@Nullable String cursorDir, String storagePrefix, String databaseName) {
        return resolveCursorFilePath(cursorDir, storagePrefix, databaseName, null);
    }

    /**
     * Resolves cursor file path for a given database, storage prefix and optional storage ID.
     *
     * <p>When {@code storageId} is provided, it is included in the file name to ensure
     * each (database, storage) pair gets its own cursor file.
     *
     * @param cursorDir     configured cursor directory (nullable)
     * @param storagePrefix prefix for the cursor file (e.g., "logstash", "loki", "alloy")
     * @param databaseName  raw database name (will be sanitized)
     * @param storageId     optional storage ID for per-storage cursor isolation
     * @return resolved cursor file path
     */
    public static Path resolveCursorFilePath(@Nullable String cursorDir, String storagePrefix,
                                             String databaseName, @Nullable String storageId) {
        Objects.requireNonNull(storagePrefix, "storagePrefix must not be null");
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        String safeName = sanitize(databaseName);
        String suffix = storageId != null ? "-" + sanitize(storageId) : "";
        if (cursorDir != null && !cursorDir.isBlank()) {
            return Paths.get(cursorDir, safeName + suffix + "-cursor.json");
        }
        return Paths.get(System.getProperty("java.io.tmpdir"),
                storagePrefix + "-cursor-" + safeName + suffix + ".json");
    }

    /**
     * Resolves the cursor file path keyed by the per-exporter {@code storageQualifier} (which is unique
     * even when several info bases share a {@code databaseName} and {@code storageId}). When a qualifier
     * is present the legacy {@code storageId}-based file (pre-2.5) is migrated to the new location once,
     * so an upgrade continues from the saved position instead of re-reading the whole log.
     *
     * @param cursorDir        configured cursor directory ({@code onec.log.<type>.cursor-file-path});
     *                         when null/blank the cursor falls back to the system temp directory
     * @param storagePrefix    cursor file prefix (e.g. "loki", "file")
     * @param databaseName     raw database name (sanitized)
     * @param storageId        storage backend id used by the legacy naming scheme; may be null
     * @param storageQualifier per-exporter discriminator; when null falls back to legacy naming
     * @return the resolved (and, if needed, migrated) cursor file path
     */
    public static Path resolveCursorFilePathWithMigration(@Nullable String cursorDir, String storagePrefix,
                                                          String databaseName,
                                                          @Nullable String storageId,
                                                          @Nullable String storageQualifier) {
        if (storageQualifier == null || storageQualifier.isBlank()) {
            return resolveCursorFilePath(cursorDir, storagePrefix, databaseName, storageId);
        }
        Path target = resolveCursorFilePath(cursorDir, storagePrefix, databaseName, storageQualifier);
        Path legacy = resolveCursorFilePath(cursorDir, storagePrefix, databaseName, storageId);
        migrateCursorFile(legacy, target);
        return target;
    }

    /**
     * Copies the legacy cursor file to the new location once, if the legacy file exists and the target
     * does not yet. A copy (not move) is used so that, in the previously-broken case where two info bases
     * shared one legacy file, both new exporters can resume from the last saved position. Failures are
     * logged and ignored — the exporter then simply re-reads from the source (at-least-once).
     */
    private static void migrateCursorFile(Path legacy, Path target) {
        try {
            if (legacy.equals(target) || !Files.exists(legacy) || Files.exists(target)) {
                return;
            }
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(legacy, target);
            log.info("Migrated legacy cursor file {} -> {}", legacy, target);
        } catch (IOException e) {
            log.warn("Failed to migrate legacy cursor file {} -> {}: {} (will re-read from source)",
                    legacy, target, e.getMessage());
        }
    }
}
