package com.onec.log.server.validation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

public final class PathValidator {

    private static final List<String> FORBIDDEN_SEQUENCES = List.of("..", "~");

    private PathValidator() {
    }

    /**
     * Validates that the path is absolute, contains no forbidden sequences, and has no symlink redirects.
     * Note: TOCTOU between toRealPath() and actual usage is a known limitation;
     * mitigation relies on restricted process permissions.
     */
    public static Optional<String> validate(String pathString) {
        if (pathString == null || pathString.isBlank()) {
            return Optional.of("Path cannot be empty");
        }

        String trimmed = pathString.trim();

        for (String forbidden : FORBIDDEN_SEQUENCES) {
            if (trimmed.contains(forbidden)) {
                return Optional.of("Path contains forbidden sequence: " + forbidden);
            }
        }

        Path path;
        try {
            path = Path.of(trimmed);
        } catch (InvalidPathException _) {
            return Optional.of("Invalid path syntax");
        }

        if (!path.isAbsolute()) {
            return Optional.of("Path must be absolute");
        }

        try {
            Path normalized = path.normalize();
            Path real = path.toRealPath();
            if (!normalized.equals(real.normalize())) {
                return Optional.of("Path contains symbolic links or redirects");
            }
        } catch (IOException _) {
            return Optional.empty();
        }

        if (Files.exists(path) && !Files.isDirectory(path)) {
            return Optional.of("Path must be a directory");
        }

        return Optional.empty();
    }
}
