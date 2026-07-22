package com.onec.log.exporter.file;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class FileStorageE2ETest {

    @TempDir
    Path tempDir;

    @Test
    void shouldWriteEventsInJsonFormat() throws Exception {
        Path outputDir = tempDir.resolve("json-output");
        Path cursorFile = tempDir.resolve("cursor-json.json");

        try (FileStorage storage = createStorage(outputDir, cursorFile, FileExportFormat.JSON)) {
            EventLogItem item = TestDataGenerator.builder()
                    .id(1L)
                    .dateTime(LocalDateTime.now())
                    .fileName("test.lgp")
                    .endPosition(100L)
                    .lgfEndPosition(200L)
                    .user("Test User")
                    .event("Test Event")
                    .comment("JSON test comment")
                    .build();

            storage.writeEventLogDataAsync(List.of(item)).join();
        }

        List<Path> outputFiles = Files.list(outputDir).toList();
        assertFalse(outputFiles.isEmpty(), "Output directory should contain files");

        String content = Files.readString(outputFiles.getFirst());
        assertTrue(content.contains("Test User"), "JSON should contain user");
        assertTrue(content.contains("Test Event"), "JSON should contain event");
        assertTrue(content.contains("JSON test comment"), "JSON should contain comment");
    }

    @Test
    void shouldWriteEventsInCsvFormat() throws Exception {
        Path outputDir = tempDir.resolve("csv-output");
        Path cursorFile = tempDir.resolve("cursor-csv.json");

        try (FileStorage storage = createStorage(outputDir, cursorFile, FileExportFormat.CSV)) {
            EventLogItem item = TestDataGenerator.builder()
                    .id(1L)
                    .dateTime(LocalDateTime.now())
                    .fileName("test.lgp")
                    .endPosition(100L)
                    .lgfEndPosition(200L)
                    .user("CsvUser")
                    .event("CsvEvent")
                    .build();

            storage.writeEventLogDataAsync(List.of(item)).join();
        }

        List<Path> outputFiles = Files.list(outputDir).toList();
        assertFalse(outputFiles.isEmpty(), "Output directory should contain files");

        String content = Files.readString(outputFiles.getFirst());
        assertTrue(content.contains(FileOutputFormatter.CSV_HEADER), "CSV should contain header");
        assertTrue(content.contains("CsvUser"), "CSV should contain user");
        assertTrue(content.contains("CsvEvent"), "CSV should contain event");
    }

    @Test
    void shouldWriteEventsInLogFormat() throws Exception {
        Path outputDir = tempDir.resolve("log-output");
        Path cursorFile = tempDir.resolve("cursor-log.json");

        try (FileStorage storage = createStorage(outputDir, cursorFile, FileExportFormat.LOG)) {
            EventLogItem item = TestDataGenerator.builder()
                    .id(1L)
                    .dateTime(LocalDateTime.now())
                    .fileName("test.lgp")
                    .endPosition(100L)
                    .lgfEndPosition(200L)
                    .user("LogUser")
                    .event("LogEvent")
                    .build();

            storage.writeEventLogDataAsync(List.of(item)).join();
        }

        List<Path> outputFiles = Files.list(outputDir).toList();
        assertFalse(outputFiles.isEmpty(), "Output directory should contain files");

        String content = Files.readString(outputFiles.getFirst());
        assertTrue(content.contains("LogUser"), "LOG should contain user");
        assertTrue(content.contains("LogEvent"), "LOG should contain event");
    }

    @Test
    void shouldWriteMultipleEvents() throws Exception {
        Path outputDir = tempDir.resolve("batch-output");
        Path cursorFile = tempDir.resolve("cursor-batch.json");

        try (FileStorage storage = createStorage(outputDir, cursorFile, FileExportFormat.JSON)) {
            List<EventLogItem> items = TestDataGenerator.generateBatch(5);

            storage.writeEventLogDataAsync(items).join();
        }

        List<Path> outputFiles = Files.list(outputDir).toList();
        assertFalse(outputFiles.isEmpty(), "Output directory should contain files");

        String content = Files.readString(outputFiles.getFirst());
        long lineCount = content.lines().filter(line -> !line.isBlank()).count();
        assertTrue(lineCount >= 5, "Should contain at least 5 JSON lines, got: " + lineCount);
    }

    @Test
    void shouldPersistCursorPosition() throws Exception {
        Path outputDir = tempDir.resolve("cursor-output");
        Path cursorFile = tempDir.resolve("cursor-position.json");

        try (FileStorage storage = createStorage(outputDir, cursorFile, FileExportFormat.JSON)) {
            EventLogItem item = TestDataGenerator.builder()
                    .id(42L)
                    .fileName("cursor-test.lgp")
                    .endPosition(12345L)
                    .lgfEndPosition(678L)
                    .build();

            storage.writeEventLogDataAsync(List.of(item)).join();
            // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
            storage.saveEventLogPositionAsync(new EventLogPosition(item.getFileName(), item.getEndPosition(), item.getLgfEndPosition(), item.getId())).join();

            var position = storage.readEventLogPositionAsync().join();

            assertNotNull(position, "Position should be persisted");
            assertEquals("cursor-test.lgp", position.getFileName());
            assertEquals(12345L, position.getEndPosition());
            assertEquals(678L, position.getLgfEndPosition());
            assertEquals(42L, position.getId());

            assertTrue(Files.exists(cursorFile), "Cursor file should exist");
            String cursorContent = Files.readString(cursorFile);
            assertTrue(cursorContent.contains("cursor-test.lgp"));
            assertTrue(cursorContent.contains("12345"));
        }
    }

    @Test
    void shouldRotateFiles() throws Exception {
        Path outputDir = tempDir.resolve("rotation-output");
        Path cursorFile = tempDir.resolve("cursor-rotation.json");

        FileStorageSettings settings = new FileStorageSettings();
        settings.setOutputDirectory(outputDir);
        settings.setFormat(FileExportFormat.JSON);
        settings.setMaxFileSizeMb(1);
        settings.setRotationEnabled(true);
        settings.setDatabaseName("rotation-test");

        String longComment = "x".repeat(5000);

        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            for (int batch = 0; batch < 10; batch++) {
                final int b = batch;
                List<EventLogItem> items = IntStream.range(0, 50)
                        .mapToObj(i -> TestDataGenerator.builder()
                                .id(b * 50L + i + 1)
                                .fileName("rotation.lgp")
                                .endPosition((b * 50L + i + 1) * 100L)
                                .lgfEndPosition((b * 50L + i + 1) * 50L)
                                .user("User " + (b * 50 + i))
                                .event("Event " + (b * 50 + i))
                                .comment(longComment)
                                .build())
                        .toList();

                storage.writeEventLogDataAsync(items).join();
            }
        }

        long fileCount = Files.list(outputDir).count();
        assertTrue(fileCount > 1, "Expected more than 1 file due to rotation, got: " + fileCount);
    }

    private FileStorage createStorage(Path outputDir, Path cursorFile, FileExportFormat format) {
        FileStorageSettings settings = new FileStorageSettings();
        settings.setOutputDirectory(outputDir);
        settings.setFormat(format);
        settings.setMaxFileSizeMb(100);
        settings.setRotationEnabled(true);
        settings.setDatabaseName("test");

        return new FileStorage(settings, cursorFile, null);
    }
}
