package com.onec.log.testkit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("MockLogFileGenerator")
class MockLogFileGeneratorTest {

    @Nested
    @DisplayName("generate")
    class GenerateTest {

        @Test
        @DisplayName("should include header when enabled")
        void shouldIncludeHeader(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("test.lgp");
            MockLogFileGenerator.create().withHeader(true).generate(path);

            String content = Files.readString(path, StandardCharsets.UTF_8);
            assertTrue(content.startsWith("1CV8LOG(ver 2.0)"));
        }

        @Test
        @DisplayName("should not include header when disabled")
        void shouldNotIncludeHeader(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("test.lgp");
            MockLogFileGenerator.create().withHeader(false).generate(path);

            String content = Files.readString(path, StandardCharsets.UTF_8);
            assertFalse(content.contains("1CV8LOG"));
        }

        @Test
        @DisplayName("should include GUID block")
        void shouldIncludeGuidBlock(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("test.lgp");
            MockLogFileGenerator.create().generate(path);

            String content = Files.readString(path, StandardCharsets.UTF_8);
            assertTrue(content.contains("{00000000-0000-0000-0000-000000000001}"));
        }

        @Test
        @DisplayName("should include raw events")
        void shouldIncludeRawEvents(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("test.lgp");
            MockLogFileGenerator.create()
                    .addRawEvent("{event1}")
                    .addRawEvent("{event2}")
                    .generate(path);

            String content = Files.readString(path, StandardCharsets.UTF_8);
            assertTrue(content.contains("{event1}"));
            assertTrue(content.contains("{event2}"));
        }

        @Test
        @DisplayName("should use LF line separator regardless of platform")
        void shouldUseLfLineSeparator(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("test.lgp");
            MockLogFileGenerator.create().addRawEvent("{e}").generate(path);

            String content = Files.readString(path, StandardCharsets.UTF_8);
            assertFalse(content.contains("\r"), "Generated file should not contain CR characters");
            assertTrue(content.contains("\n"), "Generated file should contain LF characters");
        }

        @Test
        @DisplayName("should write with specified charset")
        void shouldWriteWithSpecifiedCharset(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("test.lgp");
            MockLogFileGenerator.create()
                    .withCharset(StandardCharsets.UTF_16)
                    .withHeader(false)
                    .withGuidBlock("")
                    .addRawEvent("{Кириллица}")
                    .generate(path);

            String content = Files.readString(path, StandardCharsets.UTF_16);
            assertTrue(content.contains("Кириллица"), "Content should be readable with specified charset");
        }

        @Test
        @DisplayName("should reject null charset")
        void shouldRejectNullCharset() {
            var generator = MockLogFileGenerator.create();
            assertThrows(NullPointerException.class,
                    () -> generator.withCharset(null));
        }
    }

    @Nested
    @DisplayName("toTransactionDateHex")
    class ToTransactionDateHexTest {

        @Test
        @DisplayName("should convert known date to hex")
        void shouldConvertKnownDateToHex() {
            LocalDateTime dateTime = LocalDateTime.of(2024, 1, 15, 10, 30, 0);
            String hex = MockLogFileGenerator.toTransactionDateHex(dateTime);

            assertTrue(hex.matches("[0-9A-F]+"), "Should be uppercase hex: " + hex);
            assertFalse(hex.isEmpty());
        }

        @Test
        @DisplayName("should reject null dateTime")
        void shouldRejectNullDateTime() {
            assertThrows(NullPointerException.class,
                    () -> MockLogFileGenerator.toTransactionDateHex(null));
        }

        @Test
        @DisplayName("should produce consistent results for same input")
        void shouldBeConsistent() {
            LocalDateTime dateTime = LocalDateTime.of(2024, 6, 1, 0, 0, 0);
            String first = MockLogFileGenerator.toTransactionDateHex(dateTime);
            String second = MockLogFileGenerator.toTransactionDateHex(dateTime);
            assertEquals(first, second);
        }
    }

    @Nested
    @DisplayName("generateLgfFile")
    class GenerateLgfFileTest {

        @Test
        @DisplayName("should create lgf file with reference data")
        void shouldCreateLgfFile(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("1Cv8.lgf");
            MockLogFileGenerator.generateLgfFile(path);

            String content = Files.readString(path, StandardCharsets.UTF_8);
            assertTrue(content.contains("User 1"));
            assertTrue(content.contains("Computer 1"));
            assertTrue(content.contains("App 1"));
            assertTrue(content.contains("Event 1"));
        }
    }

    @Nested
    @DisplayName("generateLgpFile")
    class GenerateLgpFileTest {

        @Test
        @DisplayName("should create lgp file with specified event count")
        void shouldCreateLgpFile(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("test.lgp");
            MockLogFileGenerator.generateLgpFile(path, 5);

            assertTrue(Files.exists(path));
            assertTrue(Files.size(path) > 0);
        }

        @Test
        @DisplayName("should create lgp file with zero events")
        void shouldCreateLgpFileWithZeroEvents(@TempDir Path tempDir) {
            Path path = tempDir.resolve("test.lgp");
            assertDoesNotThrow(() -> MockLogFileGenerator.generateLgpFile(path, 0));
            assertTrue(Files.exists(path));
        }

        @Test
        @DisplayName("should reject negative count")
        void shouldRejectNegativeCount(@TempDir Path tempDir) {
            Path path = tempDir.resolve("test.lgp");
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> MockLogFileGenerator.generateLgpFile(path, -1));
            assertTrue(ex.getMessage().contains("count must not be negative"));
        }
    }

    @Nested
    @DisplayName("addStandardEvent")
    class AddStandardEventTest {

        @Test
        @DisplayName("should generate standard event structure")
        void shouldGenerateStandardEvent(@TempDir Path tempDir) throws IOException {
            Path path = tempDir.resolve("test.lgp");
            LocalDateTime dateTime = LocalDateTime.of(2024, 1, 15, 10, 0, 0);

            MockLogFileGenerator.create()
                    .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                            dateTime, "N", 1, 2, 3, 4, "I", "Test comment"))
                    .generate(path);

            String content = Files.readString(path, StandardCharsets.UTF_8);
            String expectedDateHex = MockLogFileGenerator.toTransactionDateHex(dateTime);
            String expectedEvent = "{20240115100000,N,{" + expectedDateHex
                    + ",0},1,2,3,0,4,I,\"Test comment\",0,{},\"\",0,0,0,0}";
            assertTrue(content.contains(expectedEvent),
                    "Expected real 1C unquoted scalar fields, got:\n" + content);
        }
    }
}
