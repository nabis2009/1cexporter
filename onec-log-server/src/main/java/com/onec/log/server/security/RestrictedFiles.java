package com.onec.log.server.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Set;

/**
 * Creates files and directories that only their owner can read.
 *
 * <p>Permissions are applied <em>at creation time</em> rather than with a chmod afterwards: the
 * window between the two calls is enough for another local process to open the file, and that file
 * holds BCrypt hashes. This mirrors {@code FieldEncryptor.createRestrictedKeyFile} in
 * {@code onec-log-core}, which does the same for {@code .storages.key}; the logic is duplicated
 * rather than shared because that method is private and widening the core module's public API for
 * a single downstream consumer is not warranted.
 *
 * <p>Every operation degrades to the plain, unrestricted variant on file systems without POSIX
 * permissions (Windows) instead of failing.
 */
final class RestrictedFiles {

    private static final Logger log = LoggerFactory.getLogger(RestrictedFiles.class);

    private static final Set<PosixFilePermission> OWNER_ONLY_FILE =
            PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> OWNER_ONLY_DIRECTORY =
            PosixFilePermissions.fromString("rwx------");

    /** Permissions that must never be present on a file holding credentials. */
    private static final Set<PosixFilePermission> SHARED_ACCESS = EnumSet.of(
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE,
            PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
            PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);

    private RestrictedFiles() {
        // utility class
    }

    static boolean posixSupported() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    /**
     * Creates a uniquely named temporary file readable only by its owner.
     *
     * <p>A unique name rather than a fixed sibling: {@code ATOMIC_MOVE} carries the temporary
     * file's mode onto the target, so a leftover from a previous run would silently donate its
     * permissions to the new credentials file.
     */
    static Path createTempFile(Path directory, String prefix, String suffix) throws IOException {
        try {
            return Files.createTempFile(directory, prefix, suffix, ownerOnly(OWNER_ONLY_FILE));
        } catch (UnsupportedOperationException _) {
            return Files.createTempFile(directory, prefix, suffix);
        }
    }

    /**
     * Creates {@code directory} and any missing parents. The restriction applies only to
     * directories actually created here — an existing directory keeps its permissions, which
     * matters because the users file often lives on a volume shared with other configuration
     * ({@code /config} in the Docker images).
     */
    static void createDirectories(Path directory) throws IOException {
        try {
            Files.createDirectories(directory, ownerOnly(OWNER_ONLY_DIRECTORY));
        } catch (UnsupportedOperationException _) {
            Files.createDirectories(directory);
        }
    }

    /**
     * Narrows an existing file to owner-only access. Best-effort: an installation upgraded from a
     * version that wrote the file under the default umask keeps running either way, but it should
     * not keep a world-readable credentials file just because nobody re-created it.
     */
    static void restrictExisting(Path file) {
        if (!posixSupported()) {
            return;
        }
        try {
            Set<PosixFilePermission> current = Files.getPosixFilePermissions(file);
            if (current.stream().noneMatch(SHARED_ACCESS::contains)) {
                return;
            }
            Files.setPosixFilePermissions(file, OWNER_ONLY_FILE);
            log.warn("Tightened permissions of {} from {} to rw------- : the file holds password "
                            + "hashes and was readable beyond its owner",
                    file.toAbsolutePath(), PosixFilePermissions.toString(current));
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            log.warn("Could not tighten permissions of {}: {}", file.toAbsolutePath(), e.toString());
        }
    }

    private static FileAttribute<Set<PosixFilePermission>> ownerOnly(Set<PosixFilePermission> permissions) {
        return PosixFilePermissions.asFileAttribute(permissions);
    }
}
