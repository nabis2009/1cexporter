package com.onec.log.server.health;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;

/**
 * Base health indicator for cursor file storage directories.
 *
 * <p>Checks that the configured cursor directory is accessible and writable
 * by creating and immediately deleting a temporary probe file.
 *
 * <p>Subclasses provide the storage name (for logging) and the cursor directory path
 * resolved from their specific configuration section.
 */
abstract class AbstractCursorHealthIndicator implements HealthIndicator {

    private static final String PROBE_FILE_PREFIX = ".health-probe-";
    private static final String DETAIL_DIRECTORY = "directory";
    private static final String DETAIL_ERROR = "error";

    private final Logger log = LoggerFactory.getLogger(getClass());
    private final Path cursorDirectory;
    private final String storageName;

    /**
     * @param cursorDirectory resolved cursor directory path, must not be null
     * @param storageName     human-readable storage name for log messages (e.g. "Loki", "Alloy")
     */
    protected AbstractCursorHealthIndicator(Path cursorDirectory, String storageName) {
        this.cursorDirectory = Objects.requireNonNull(cursorDirectory, "cursorDirectory must not be null");
        this.storageName = Objects.requireNonNull(storageName, "storageName must not be null");
    }

    @Override
    public Health health() {
        try {
            if (!Files.exists(cursorDirectory)) {
                return Health.down()
                        .withDetail(DETAIL_DIRECTORY, cursorDirectory.toString())
                        .withDetail(DETAIL_ERROR, "Cursor directory does not exist")
                        .build();
            }

            if (!Files.isDirectory(cursorDirectory)) {
                return Health.down()
                        .withDetail(DETAIL_DIRECTORY, cursorDirectory.toString())
                        .withDetail(DETAIL_ERROR, "Path exists but is not a directory")
                        .build();
            }

            if (!Files.isWritable(cursorDirectory)) {
                return Health.down()
                        .withDetail(DETAIL_DIRECTORY, cursorDirectory.toString())
                        .withDetail(DETAIL_ERROR, "Directory is not writable")
                        .build();
            }

            probeWrite();

            return Health.up()
                    .withDetail(DETAIL_DIRECTORY, cursorDirectory.toString())
                    .build();
        } catch (IOException e) {
            // Санитайзер общий с остальными базами: здесь в сообщении ожидаются пути, а не
            // креды, но полагаться на это нельзя — исключение приходит из произвольного слоя ФС.
            log.warn("{} cursor directory health check failed: {}",
                    storageName, HealthMessages.sanitize(e.getMessage()));
            return Health.down()
                    .withDetail(DETAIL_DIRECTORY, cursorDirectory.toString())
                    .withDetail(DETAIL_ERROR, HealthMessages.sanitize(e.getMessage()))
                    .build();
        } catch (Exception e) {
            log.warn("{} cursor directory health check failed unexpectedly: {}",
                    storageName, HealthMessages.sanitize(e.getMessage()));
            return Health.down()
                    .withDetail(DETAIL_DIRECTORY, cursorDirectory.toString())
                    .withDetail(DETAIL_ERROR,
                            e.getClass().getSimpleName() + ": " + HealthMessages.sanitize(e.getMessage()))
                    .build();
        }
    }

    private void probeWrite() throws IOException {
        Path probe = Files.createTempFile(cursorDirectory, PROBE_FILE_PREFIX, null);
        Files.deleteIfExists(probe);
    }

    /**
     * Resolves cursor directory from a nullable cursor file path.
     * Falls back to system temp directory when the path is null or blank.
     *
     * @param cursorFilePath configured cursor file path, may be null
     * @return resolved directory path, never null
     */
    static Path resolveCursorDirectory(String cursorFilePath) {
        if (cursorFilePath != null && !cursorFilePath.isBlank()) {
            return Paths.get(cursorFilePath);
        }
        return Paths.get(System.getProperty("java.io.tmpdir"));
    }
}
