package com.onec.log.testkit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogGeneratorTest {

    @Nested
    @DisplayName("createValidLog")
    class CreateValidLogTest {

        @Test
        @DisplayName("should throw NullPointerException when path is null")
        void shouldThrowNpeWhenPathIsNull() {
            NullPointerException exception = assertThrows(
                NullPointerException.class,
                () -> LogGenerator.createValidLog(null, 10)
            );
            assertEquals("path must not be null", exception.getMessage());
        }

        @Test
        @DisplayName("should throw IllegalArgumentException when eventCount is negative")
        void shouldThrowIaeWhenEventCountIsNegative(@TempDir Path tempDir) {
            Path logPath = tempDir.resolve("test.lgp");

            IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> LogGenerator.createValidLog(logPath, -1)
            );
            assertTrue(exception.getMessage().contains("eventCount must not be negative"));
        }

        @Test
        @DisplayName("should create log file successfully with valid parameters")
        void shouldCreateLogFileWithValidParameters(@TempDir Path tempDir) {
            Path logPath = tempDir.resolve("test.lgp");

            assertDoesNotThrow(() -> LogGenerator.createValidLog(logPath, 5));

            assertTrue(logPath.toFile().exists());
            assertTrue(logPath.toFile().length() > 0);
        }

        @Test
        @DisplayName("should create empty log file when eventCount is zero")
        void shouldCreateLogFileWithZeroEvents(@TempDir Path tempDir) {
            Path logPath = tempDir.resolve("test.lgp");

            assertDoesNotThrow(() -> LogGenerator.createValidLog(logPath, 0));

            assertTrue(logPath.toFile().exists());
        }
    }

    @Nested
    @DisplayName("createComplexLog")
    class CreateComplexLogTest {

        @Test
        @DisplayName("should throw NullPointerException when path is null")
        void shouldThrowNpeWhenPathIsNull() {
            NullPointerException exception = assertThrows(
                NullPointerException.class,
                () -> LogGenerator.createComplexLog(null)
            );
            assertEquals("path must not be null", exception.getMessage());
        }

        @Test
        @DisplayName("should create complex log file successfully")
        void shouldCreateComplexLogFile(@TempDir Path tempDir) {
            Path logPath = tempDir.resolve("complex.lgp");

            assertDoesNotThrow(() -> LogGenerator.createComplexLog(logPath));

            assertTrue(logPath.toFile().exists());
            assertTrue(logPath.toFile().length() > 0);
        }
    }

    @Nested
    @DisplayName("createCorruptedLog")
    class CreateCorruptedLogTest {

        @Test
        @DisplayName("should throw NullPointerException when path is null")
        void shouldThrowNpeWhenPathIsNull() {
            NullPointerException exception = assertThrows(
                NullPointerException.class,
                () -> LogGenerator.createCorruptedLog(null)
            );
            assertEquals("path must not be null", exception.getMessage());
        }

        @Test
        @DisplayName("should create corrupted log file successfully")
        void shouldCreateCorruptedLogFile(@TempDir Path tempDir) {
            Path logPath = tempDir.resolve("corrupted.lgp");

            assertDoesNotThrow(() -> LogGenerator.createCorruptedLog(logPath));

            assertTrue(logPath.toFile().exists());
            assertTrue(logPath.toFile().length() > 0);
        }
    }
}
