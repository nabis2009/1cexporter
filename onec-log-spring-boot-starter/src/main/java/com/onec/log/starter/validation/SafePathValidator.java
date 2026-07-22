package com.onec.log.starter.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Validates that a file path does not contain path traversal sequences,
 * and optionally verifies file-system accessibility.
 *
 * <p>Structural checks (always applied):
 * <ul>
 *   <li>Rejects null-byte characters.</li>
 *   <li>Rejects paths whose normalized form contains {@code ..} components.</li>
 *   <li>Rejects values that are not syntactically valid paths.</li>
 * </ul>
 *
 * <p>Optional checks (enabled via {@link SafePath#checkReadable()},
 * {@link SafePath#checkWritable()}, {@link SafePath#resolveSymlinks()}):
 * <ul>
 *   <li>readable/writable existence test;</li>
 *   <li>symlink resolution through {@code toRealPath()};</li>
 *   <li>a POSIX warning (logged, not failing) for world-readable files.</li>
 * </ul>
 *
 * <p>Null and blank values are considered valid to allow optional fields.
 */
public class SafePathValidator implements ConstraintValidator<SafePath, String> {

    private static final Logger logger = LoggerFactory.getLogger(SafePathValidator.class);

    private boolean checkReadable;
    private boolean checkWritable;
    private boolean resolveSymlinks;

    @Override
    public void initialize(SafePath constraintAnnotation) {
        this.checkReadable = constraintAnnotation.checkReadable();
        this.checkWritable = constraintAnnotation.checkWritable();
        this.resolveSymlinks = constraintAnnotation.resolveSymlinks();
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null || value.isBlank()) {
            return true;
        }
        if (!isSafePath(value)) {
            return false;
        }

        Path path;
        try {
            path = Path.of(value).normalize();
        } catch (InvalidPathException _) {
            return false;
        }

        if (resolveSymlinks && Files.exists(path)) {
            try {
                path = path.toRealPath();
            } catch (IOException e) {
                logger.debug("toRealPath failed for '{}': {}", value, e.getMessage());
                // fall through to accessibility checks using non-resolved path
            }
        }

        if (checkReadable && !Files.isReadable(path)) {
            return false;
        }
        if (checkWritable && !Files.isWritable(path)) {
            return false;
        }

        warnIfWorldReadable(path);
        return true;
    }

    static boolean isSafePath(String path) {
        if (path.contains("\0")) {
            return false;
        }

        try {
            Path normalized = Path.of(path).normalize();
            for (Path component : normalized) {
                if ("..".equals(component.toString())) {
                    return false;
                }
            }
            return true;
        } catch (InvalidPathException _) {
            return false;
        }
    }

    private static void warnIfWorldReadable(Path path) {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return;
        }
        // Optimistic read: NoSuchFileException (subclass of IOException) is expected
        // if the path disappears between validation steps (TOCTOU-safe — we do not
        // pre-check existence) and is treated as a silent no-op.
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(path);
            if (perms.contains(PosixFilePermission.OTHERS_READ) && logger.isWarnEnabled()) {
                logger.warn("Path '{}' is world-readable ({}); consider tightening permissions",
                        path, PosixFilePermissions.toString(perms));
            }
        } catch (NoSuchFileException _) {
            // Path vanished between resolution and permission check — nothing to warn about.
        } catch (IOException | UnsupportedOperationException e) {
            logger.debug("POSIX permission check skipped for '{}': {}", path, e.getMessage());
        }
    }
}
