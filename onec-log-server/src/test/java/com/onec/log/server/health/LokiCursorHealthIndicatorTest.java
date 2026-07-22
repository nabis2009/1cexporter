package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import com.onec.log.starter.properties.OnecLogLokiProperties;

@DisplayName("LokiCursorHealthIndicator")
class LokiCursorHealthIndicatorTest {

    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        properties = new OnecLogProperties();
    }

    @Nested
    @DisplayName("When cursor directory is writable")
    class WhenWritable {

        @Test
        @DisplayName("should return UP status with directory detail")
        void shouldReturnUpWhenDirectoryIsWritable(@TempDir Path tempDir) {
            OnecLogLokiProperties loki = new OnecLogLokiProperties();
            loki.setEnabled(true);
            loki.setCursorFilePath(tempDir.toString());
            properties.setLoki(loki);

            var indicator = new LokiCursorHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("directory", tempDir.toString());
        }
    }

    @Nested
    @DisplayName("When cursor directory is not writable")
    @DisabledOnOs(OS.WINDOWS)
    class WhenNotWritable {

        @Test
        @DisplayName("should return DOWN when directory is read-only")
        void shouldReturnDownWhenDirectoryIsReadOnly(@TempDir Path tempDir) throws IOException {
            Path readOnlyDir = tempDir.resolve("readonly");
            Files.createDirectory(readOnlyDir);
            readOnlyDir.toFile().setWritable(false);

            try {
                boolean probeCreated = readOnlyDir.resolve("probe").toFile().createNewFile();
                if (probeCreated) {
                    Files.deleteIfExists(readOnlyDir.resolve("probe"));
                    readOnlyDir.toFile().setWritable(true);
                    assumeTrue(false, "Skipped: running as root (file permissions not enforced)");
                }
            } catch (IOException _) {
                // Permission denied -- permissions are enforced, test can proceed
            }

            try {
                OnecLogLokiProperties loki = new OnecLogLokiProperties();
                loki.setEnabled(true);
                loki.setCursorFilePath(readOnlyDir.toString());
                properties.setLoki(loki);

                var indicator = new LokiCursorHealthIndicator(properties);
                Health health = indicator.health();

                assertThat(health.getStatus()).isEqualTo(Status.DOWN);
                assertThat(health.getDetails()).containsKey("error");
                assertThat(health.getDetails()).containsEntry("directory", readOnlyDir.toString());
            } finally {
                readOnlyDir.toFile().setWritable(true);
            }
        }
    }

    @Nested
    @DisplayName("When cursor directory does not exist")
    class WhenNonExistent {

        @Test
        @DisplayName("should return DOWN when directory does not exist")
        void shouldReturnDownWhenDirectoryDoesNotExist(@TempDir Path tempDir) {
            Path newDir = tempDir.resolve("non-existent-dir");

            OnecLogLokiProperties loki = new OnecLogLokiProperties();
            loki.setEnabled(true);
            loki.setCursorFilePath(newDir.toString());
            properties.setLoki(loki);

            var indicator = new LokiCursorHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "Cursor directory does not exist");
            assertThat(health.getDetails()).containsEntry("directory", newDir.toString());
        }
    }

    @Nested
    @DisplayName("When cursorFilePath is not configured")
    class WhenDefaultTempDir {

        @Test
        @DisplayName("should fall back to system temp directory")
        void shouldFallBackToSystemTempDirectory() {
            OnecLogLokiProperties loki = new OnecLogLokiProperties();
            loki.setEnabled(true);
            loki.setCursorFilePath(null);
            properties.setLoki(loki);

            var indicator = new LokiCursorHealthIndicator(properties);
            Health health = indicator.health();

            Path expectedDir = Paths.get(System.getProperty("java.io.tmpdir"));
            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails().get("directory")).hasToString(expectedDir.toString());
        }

        @Test
        @DisplayName("should fall back to system temp directory when path is blank")
        void shouldFallBackWhenPathIsBlank() {
            OnecLogLokiProperties loki = new OnecLogLokiProperties();
            loki.setEnabled(true);
            loki.setCursorFilePath("   ");
            properties.setLoki(loki);

            var indicator = new LokiCursorHealthIndicator(properties);
            Health health = indicator.health();

            Path expectedDir = Paths.get(System.getProperty("java.io.tmpdir"));
            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails().get("directory")).hasToString(expectedDir.toString());
        }
    }

    @Nested
    @DisplayName("When path exists but is a regular file")
    class WhenPathIsFile {

        @Test
        @DisplayName("should return DOWN when path is not a directory")
        void shouldReturnDownWhenPathIsFile(@TempDir Path tempDir) throws IOException {
            Path filePath = tempDir.resolve("not-a-dir");
            Files.createFile(filePath);

            OnecLogLokiProperties loki = new OnecLogLokiProperties();
            loki.setEnabled(true);
            loki.setCursorFilePath(filePath.toString());
            properties.setLoki(loki);

            var indicator = new LokiCursorHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "Path exists but is not a directory");
        }
    }

    @Nested
    @DisplayName("resolveLokiCursorDirectory")
    class ResolveCursorDirectory {

        @Test
        @DisplayName("should return temp dir when config is null")
        void shouldReturnTempDirWhenConfigIsNull() {
            Path result = LokiCursorHealthIndicator.resolveLokiCursorDirectory(null);

            assertThat(result).isEqualTo(Paths.get(System.getProperty("java.io.tmpdir")));
        }

        @Test
        @DisplayName("should return configured path when set")
        void shouldReturnConfiguredPath() {
            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setCursorFilePath("/var/lib/1cexporter/loki-cursors");

            Path result = LokiCursorHealthIndicator.resolveLokiCursorDirectory(config);

            assertThat(result).hasToString("/var/lib/1cexporter/loki-cursors");
        }

        @Test
        @DisplayName("should return temp dir when cursorFilePath is blank")
        void shouldReturnTempDirWhenPathIsBlank() {
            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setCursorFilePath("  ");

            Path result = LokiCursorHealthIndicator.resolveLokiCursorDirectory(config);

            assertThat(result).isEqualTo(Paths.get(System.getProperty("java.io.tmpdir")));
        }
    }
}
