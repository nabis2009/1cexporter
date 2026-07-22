package com.onec.log.exporter.file;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class FileStorageTest {

    private static final long BYTES_PER_MB = 1024L * 1024L;

    @TempDir
    Path tempDir;

    private Path cursorFile;

    @BeforeEach
    void setUp() {
        cursorFile = tempDir.resolve("cursor.json");
    }

    @Test
    void writeJsonFormat_createsFileWithContent() throws Exception {
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);
        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            storage.writeEventLogDataAsync(List.of(createItem(1))).join();
        }

        Path dataFile;
        try (Stream<Path> files = Files.list(tempDir)) {
            dataFile = files
                    .filter(p -> p.toString().endsWith(".json"))
                    .filter(p -> !p.getFileName().toString().contains("cursor"))
                    .findFirst()
                    .orElseThrow();
        }
        String content = Files.readString(dataFile);
        assertTrue(content.contains("\"event\":\"TestEvent\""));
    }

    @Test
    void writeCsvFormat_includesHeader() throws Exception {
        FileStorageSettings settings = createSettings(FileExportFormat.CSV);
        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            storage.writeEventLogDataAsync(List.of(createItem(1))).join();
        }

        Path dataFile;
        try (Stream<Path> files = Files.list(tempDir)) {
            dataFile = files
                    .filter(p -> p.toString().endsWith(".csv"))
                    .findFirst()
                    .orElseThrow();
        }
        String content = Files.readString(dataFile);
        assertTrue(content.startsWith("DateTime,TransactionStatus"));
        assertTrue(content.contains("TestUser"));
    }

    @Test
    void writeLogFormat_createsStructuredLog() throws Exception {
        FileStorageSettings settings = createSettings(FileExportFormat.LOG);
        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            storage.writeEventLogDataAsync(List.of(createItem(1))).join();
        }

        Path dataFile;
        try (Stream<Path> files = Files.list(tempDir)) {
            dataFile = files
                    .filter(p -> p.toString().endsWith(".log"))
                    .findFirst()
                    .orElseThrow();
        }
        String content = Files.readString(dataFile);
        assertTrue(content.contains("[Информация]"));
        assertTrue(content.contains("TestEvent"));
    }

    @Test
    void cursorPersistence_savesAfterWrite() throws Exception {
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);
        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            storage.writeEventLogDataAsync(List.of(createItem(42))).join();
            // Cursor persistence is decoupled from the data write and driven by the exporter's
            // gap-free watermark via saveEventLogPositionAsync.
            storage.saveEventLogPositionAsync(new EventLogPosition("test.lgp", 1000L, 500L, 42L)).join();
        }

        assertTrue(Files.exists(cursorFile), "Cursor file should exist after position save");
        String cursorContent = Files.readString(cursorFile);
        assertTrue(cursorContent.contains("\"id\"") && cursorContent.contains("42"));
    }

    @Test
    void resumeFromCursor_readsPersistedPosition() {
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);
        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            storage.writeEventLogDataAsync(List.of(createItem(99))).join();
            // The exporter watermark persists the cursor; emulate it here.
            storage.saveEventLogPositionAsync(new EventLogPosition("test.lgp", 1000L, 500L, 99L)).join();
        }

        try (FileStorage storage2 = new FileStorage(settings, cursorFile, null)) {
            EventLogPosition position = storage2.readEventLogPositionAsync().join();
            assertNotNull(position);
            assertEquals(99L, position.getId());
            assertEquals("test.lgp", position.getFileName());
        }
    }

    @Test
    void close_doesNotThrow() {
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);
        FileStorage storage = new FileStorage(settings, cursorFile, null);
        assertDoesNotThrow(storage::close);
    }

    @Test
    void rotation_createsNewFileWhenSizeLimitExceeded() throws Exception {
        FileStorageSettings settings = new FileStorageSettings();
        settings.setOutputDirectory(tempDir);
        settings.setFormat(FileExportFormat.JSON);
        settings.setMaxFileSizeMb(1); // 1 MB limit
        settings.setRotationEnabled(true);
        settings.setDatabaseName("rot");

        // Write enough data to exceed 1MB (each item ~400 bytes, 3000 items ~1.2MB)
        List<EventLogItem> largeBatch = java.util.stream.LongStream.rangeClosed(1, 3000)
                .mapToObj(FileStorageTest::createItem)
                .toList();

        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            storage.writeEventLogDataAsync(largeBatch).join();
            // Second write triggers rotation check (file > 1MB) — must create a new file
            storage.writeEventLogDataAsync(List.of(createItem(9999))).join();
            // Cursor is persisted by the exporter watermark, not the write itself.
            storage.saveEventLogPositionAsync(new EventLogPosition("test.lgp", 1000L, 500L, 9999L)).join();
        }

        List<Path> dataFiles;
        try (Stream<Path> files = Files.list(tempDir)) {
            dataFiles = files
                    .filter(p -> p.getFileName().toString().startsWith("rot-events-") && p.toString().endsWith(".json"))
                    .toList();
        }
        assertTrue(dataFiles.size() >= 2,
                "Rotation must create a second file, but found: " + dataFiles.stream()
                        .map(p -> p.getFileName().toString()).toList());

        // First file should be ~1MB, second file should contain the last item
        Path firstFile = dataFiles.stream()
                .filter(p -> !p.getFileName().toString().contains("-1.json"))
                .findFirst().orElseThrow();
        Path rotatedFile = dataFiles.stream()
                .filter(p -> p.getFileName().toString().contains("-1.json"))
                .findFirst().orElseThrow();
        assertTrue(Files.size(firstFile) >= BYTES_PER_MB,
                "First file should be >= 1MB");
        assertTrue(Files.size(rotatedFile) < BYTES_PER_MB,
                "Rotated file should be < 1MB");

        // Verify cursor was updated to last written item
        assertTrue(Files.exists(cursorFile));
        String cursorContent = Files.readString(cursorFile);
        assertTrue(cursorContent.contains("\"id\"") && cursorContent.contains("9999"));
    }

    @Test
    void writeAfterClose_failsGracefully() {
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);
        FileStorage storage = new FileStorage(settings, cursorFile, null);
        storage.close();

        var future = storage.writeEventLogDataAsync(List.of(createItem(1)));
        var ex = assertThrows(CompletionException.class, future::join);
        assertInstanceOf(FileStorageException.class, ex.getCause());
    }

    private FileStorageSettings createSettings(FileExportFormat format) {
        FileStorageSettings settings = new FileStorageSettings();
        settings.setOutputDirectory(tempDir);
        settings.setFormat(format);
        settings.setMaxFileSizeMb(100);
        settings.setRotationEnabled(false);
        settings.setDatabaseName("test");
        return settings;
    }

    private static EventLogItem createItem(long id) {
        return new EventLogItem(
                "test.lgp", 1000L, 500L, id,
                LocalDateTime.of(2025, 6, 15, 10, 30, 0),
                TransactionStatus.NONE, null, 0L,
                null, "TestUser", "SERVER01", "Designer",
                0L, "TestEvent", Severity.INFORMATION,
                "Comment", null, "Metadata",
                "Data", "DataPresentation",
                "server01", 1541, 0, 12345L
        );
    }
}
