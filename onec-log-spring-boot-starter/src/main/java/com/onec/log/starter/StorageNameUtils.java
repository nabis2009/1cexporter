package com.onec.log.starter;

import com.onec.log.exporter.spill.DiskSpillWriter;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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

    /**
     * Suffix used in place of a {@code storageQualifier} when the caller does not supply one.
     *
     * <p>Deliberately <b>not</b> the bare database directory. If unqualified writers kept the legacy
     * path, that very directory would be both a live write target and the source that
     * {@link #resolveSpillDirectoryWithMigration} drains — on every session, not once per upgrade —
     * so a qualified and an unqualified writer for the same {@code (destination, database)} pair could
     * not coexist: the second would carry off the first one's buffer, replay it into a foreign primary
     * and leave the victim charging a phantom eviction. With a sentinel the legacy directory is
     * nobody's write target, and draining it is unambiguous.
     *
     * <p>Note what the sentinel does <em>not</em> buy: all unqualified callers share one
     * {@code <db>-_none} bucket, so between themselves they get no isolation at all — it has merely
     * moved. Only the three-argument {@code createStorage} yields a per-exporter buffer.
     */
    static final String NO_QUALIFIER_SUFFIX = "_none";

    /** Upper bound on rename attempts when adopting a legacy file whose name is already taken. */
    private static final int MAX_ADOPTION_ATTEMPTS = 1000;

    /**
     * Resolves the spill directory of one exporter: {@code <base>/<destination>/<db>-<qualifier>}.
     *
     * <p>The qualifier is a suffix on the database directory rather than an extra nesting level, which
     * mirrors {@link #resolveCursorFilePath(String, String, String, String)} — cursors already isolate
     * exporters by putting the qualifier in the slot the legacy {@code storageId} occupied — and keeps
     * the directory depth at two, so consumers that walk the tree by hand are unaffected.
     *
     * @param baseDirectory    configured spill root
     * @param destination      backend type, as resolved by {@code StorageDestinationResolver}
     * @param databaseName     raw database name (sanitized)
     * @param storageQualifier per-exporter discriminator; null or blank falls back to a sentinel
     * @return the directory this exporter owns
     */
    public static Path resolveSpillDirectory(Path baseDirectory, String destination,
                                             String databaseName, @Nullable String storageQualifier) {
        Objects.requireNonNull(baseDirectory, "baseDirectory must not be null");
        Objects.requireNonNull(destination, "destination must not be null");
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        String suffix = storageQualifier == null || storageQualifier.isBlank()
                ? NO_QUALIFIER_SUFFIX
                : sanitize(storageQualifier);
        return baseDirectory.resolve(destination).resolve(sanitize(databaseName) + "-" + suffix);
    }

    /**
     * Same as {@link #resolveSpillDirectory}, but first adopts whatever a pre-isolation version left in
     * {@code <base>/<destination>/<db>} — that directory is abandoned by construction, since every
     * writer now carries a suffix.
     *
     * <p><b>Must be called before the {@code DiskSpillWriter} is constructed.</b> Its constructor seeds
     * both the size budget and the file-name sequence from a single directory listing, so files adopted
     * afterwards would be invisible to the cap and to the sequence.
     *
     * <p>Files are <b>moved</b>, not copied. Copying would manufacture guaranteed duplicates, and a
     * failed move costs nothing: any spill file that still exists implies its producer's durable cursor
     * sits before its contents, so the events are re-read from the source log (at-least-once holds).
     * For the same reason every failure here is logged and swallowed — adoption must never keep an
     * exporter from starting.
     *
     * <p>Two exporters racing for the same legacy files are safe: {@code ATOMIC_MOVE} gives each file
     * exactly one winner and the loser sees {@link NoSuchFileException}. How the files split between
     * them is arbitrary, which is unavoidable — a shared legacy directory was an unattributable mix to
     * begin with.
     *
     * @return the directory this exporter owns, after adoption
     */
    public static Path resolveSpillDirectoryWithMigration(Path baseDirectory, String destination,
                                                          String databaseName,
                                                          @Nullable String storageQualifier) {
        Path target = resolveSpillDirectory(baseDirectory, destination, databaseName, storageQualifier);
        Path legacy = baseDirectory.resolve(destination).resolve(sanitize(databaseName));
        migrateSpillFiles(legacy, target);
        return target;
    }

    private static void migrateSpillFiles(Path legacyDir, Path targetDir) {
        try {
            // The common case — nothing to adopt — costs one stat and says nothing: a storage is
            // created per exporter session, so a "nothing to migrate" line would repeat on every
            // restart cycle.
            if (!Files.isDirectory(legacyDir)) {
                return;
            }
            List<Path> orphans;
            try (Stream<Path> entries = Files.list(legacyDir)) {
                orphans = entries.filter(Files::isRegularFile)
                        .filter(DiskSpillWriter::isSpillFile)
                        .toList();
            }
            if (orphans.isEmpty()) {
                // The target is created lazily by the writer under its own lock; creating it here
                // would litter the tree with empty directories and fail loudly on read-only volumes.
                return;
            }
            Files.createDirectories(targetDir);
            int adopted = 0;
            for (Path orphan : orphans) {
                if (adopt(orphan, targetDir)) {
                    adopted++;
                }
            }
            if (adopted > 0) {
                log.info("Adopted {} legacy spill file(s) {} -> {}", adopted, legacyDir, targetDir);
            }
        } catch (IOException e) {
            log.warn("Failed to adopt legacy spill files from {}: {} (they stay where they are)",
                    legacyDir, e.getMessage());
        }
    }

    /**
     * Moves one legacy file into {@code targetDir}, shifting its sequence number if the name is taken.
     *
     * <p>Leaving a colliding file behind is not an option: the storage is created per session and the
     * legacy directory is never deleted, so the warning would repeat forever while the file stayed
     * invisible to the owning writer and still counted towards the reported buffer size.
     */
    private static boolean adopt(Path source, Path targetDir) {
        String name = source.getFileName().toString();
        for (int attempt = 0; attempt < MAX_ADOPTION_ATTEMPTS; attempt++) {
            String candidate = attempt == 0 ? name : DiskSpillWriter.shiftSequence(name, attempt);
            if (candidate == null) {
                log.warn("Cannot adopt legacy spill file {}: its name does not follow the spill scheme "
                        + "and the target name is taken", source);
                return false;
            }
            Path target = targetDir.resolve(candidate);
            // The name is reserved with an atomic create rather than probed with exists(): ATOMIC_MOVE
            // is rename(2) on POSIX, which REPLACES the destination silently and never raises
            // FileAlreadyExistsException. Moving straight onto a taken name would therefore destroy
            // another buffer's batch — the very defect this isolation work exists to remove.
            try {
                Files.createFile(target);
            } catch (FileAlreadyExistsException _) {
                continue; // taken; retry with a shifted sequence, timestamp (and thus TTL) preserved
            } catch (IOException e) {
                log.warn("Cannot adopt legacy spill file {}: {} (left in place)", source, e.getMessage());
                return false;
            }
            try {
                // REPLACE_EXISTING targets only the empty placeholder just created above.
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (NoSuchFileException _) {
                // Another exporter adopted it first. Nothing was lost; drop our placeholder.
                deleteQuietly(target);
                return false;
            } catch (AtomicMoveNotSupportedException e) {
                // No copy-then-delete fallback on purpose: a truncated JSONL is read back with the
                // unparsable lines silently dropped, which turns a visible failure into silent
                // partial loss. Sibling directories share a filesystem, so this is near-unreachable.
                log.warn("Cannot adopt legacy spill file {} atomically: {} (left in place)",
                        source, e.getMessage());
                deleteQuietly(target);
                return false;
            } catch (IOException e) {
                log.warn("Cannot adopt legacy spill file {}: {} (left in place)", source, e.getMessage());
                deleteQuietly(target);
                return false;
            }
        }
        log.warn("Cannot adopt legacy spill file {} after {} attempts (left in place)",
                source, MAX_ADOPTION_ATTEMPTS);
        return false;
    }

    /** Drops a name reservation that never received its file. */
    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("Left an empty spill placeholder {} behind: {}", path, e.getMessage());
        }
    }
}
