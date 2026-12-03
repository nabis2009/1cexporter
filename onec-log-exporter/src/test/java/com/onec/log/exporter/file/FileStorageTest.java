package com.onec.log.exporter.file;

import com.onec.log.exporter.logstash.LogstashStorageException;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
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

    /**
     * A cursor flush that fails reaches the persister as a failed save, not as a cursor on disk: the
     * flush used to log and return, and the save completed normally (#138). Pointing the cursor at a
     * directory makes the write fail deterministically.
     */
    @Test
    void cursorPersistence_failsWhenTheCursorCannotBeWritten() throws Exception {
        Path unwritable = tempDir.resolve("cursor-as-directory");
        Files.createDirectory(unwritable);
        try (FileStorage storage = new FileStorage(createSettings(FileExportFormat.JSON), unwritable, null)) {
            var save = storage.saveEventLogPositionAsync(new EventLogPosition("test.lgp", 1000L, 500L, 42L));

            var thrown = assertThrows(ExecutionException.class, () -> save.get(5, TimeUnit.SECONDS));
            assertInstanceOf(LogstashStorageException.class, thrown.getCause());
        }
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

    // === durability (#8) ==========================================================================

    /**
     * The ordering guarantee the whole fix exists for: events must be on the device before the
     * cursor that points past them is written. File storage has no spill buffer (it would share the
     * failing disk), so a cursor that outruns the data leaves a gap nothing can recover or report.
     *
     * <p>Asserted through a recording syncer because fsync is not observable from Java — no API
     * tells you whether bytes reached the platter.
     */
    @Test
    void syncsDataBeforeCursorIsPersisted() throws Exception {
        RecordingSyncer syncer = new RecordingSyncer();
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);

        try (FileStorage storage = new FileStorage(settings, cursorFile, null, syncer)) {
            storage.writeEventLogDataAsync(List.of(createItem(1))).join();
            syncer.events.add("cursor");
            storage.saveEventLogPositionAsync(new EventLogPosition("test.lgp", 1000L, 500L, 1L)).join();
        }

        assertTrue(syncer.events.indexOf("force") >= 0, "data must be forced to disk");
        assertTrue(syncer.events.indexOf("force") < syncer.events.indexOf("cursor"),
                "data must be durable before the cursor advances, but calls were: " + syncer.events);
    }

    /**
     * One force per batch — not per line, not per file. Fsync on a virtual thread pins its carrier,
     * so the call count is the whole cost model of this feature.
     */
    @Test
    void forcesOnceForEachBatch() throws Exception {
        RecordingSyncer syncer = new RecordingSyncer();
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);

        try (FileStorage storage = new FileStorage(settings, cursorFile, null, syncer)) {
            storage.writeEventLogDataAsync(List.of(createItem(1), createItem(2), createItem(3))).join();
            storage.writeEventLogDataAsync(List.of(createItem(4), createItem(5))).join();
        }

        assertEquals(2, syncer.forceCount, "two batches must produce exactly two forces, got: " + syncer.events);
    }

    /**
     * {@code onec.log.file.fsync=false} must actually reach the write path, and the data must still
     * be written. Asserting on a syncer handed in by the test would prove nothing here — the point
     * is that the <em>public</em> constructor derives the syncer from the setting.
     */
    @Test
    void fsyncDisabled_doesNotForce() throws Exception {
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);
        settings.setFsync(false);

        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            assertSame(FileSyncer.NOOP, storage.syncerForTest(),
                    "fsync=false must disable forcing, not merely be stored in settings");
            storage.writeEventLogDataAsync(List.of(createItem(7))).join();
        }

        String content = Files.readString(findDataFile(".json"));
        assertTrue(content.contains("\"id\":7"), "data must still be written when fsync is off");
    }

    /** The default is durable: nobody has to opt in to not losing data. */
    @Test
    void fsyncEnabledByDefault_usesRealSyncer() {
        try (FileStorage storage = new FileStorage(createSettings(FileExportFormat.JSON), cursorFile, null)) {
            assertSame(FileSyncer.DEFAULT, storage.syncerForTest());
        }
    }

    /**
     * The directory entry is forced only when a file is actually created. Fsyncing the parent on
     * every batch would be a pure cost; never fsyncing it would leave the name unreachable after a
     * power loss even though the contents survived.
     */
    @Test
    void rotation_syncsParentDirectoryOnlyForNewFiles() throws Exception {
        RecordingSyncer syncer = new RecordingSyncer();
        FileStorageSettings settings = createSettings(FileExportFormat.JSON);
        settings.setMaxFileSizeMb(1);
        settings.setRotationEnabled(true);
        settings.setDatabaseName("rot");

        List<EventLogItem> largeBatch = java.util.stream.LongStream.rangeClosed(1, 3000)
                .mapToObj(FileStorageTest::createItem)
                .toList();

        try (FileStorage storage = new FileStorage(settings, cursorFile, null, syncer)) {
            storage.writeEventLogDataAsync(largeBatch).join();          // creates file 1
            storage.writeEventLogDataAsync(List.of(createItem(9998))).join(); // rotates -> creates file 2
            storage.writeEventLogDataAsync(List.of(createItem(9999))).join(); // appends to file 2
        }

        assertEquals(2, syncer.dirForceCount,
                "one directory fsync per created file, none for plain appends; calls: " + syncer.events);
        assertEquals(3, syncer.forceCount, "every batch is still forced");
    }

    /**
     * The CSV header is guarded by {@code compareAndSet(...) && Files.size(...) == 0}, which consumes
     * the CAS before the size is even looked at. Rotation resets the flag, so a second file must get
     * its own single header — and nothing covered this before the switch to channel writes.
     */
    @Test
    void csvRotation_writesHeaderExactlyOncePerFile() throws Exception {
        FileStorageSettings settings = createSettings(FileExportFormat.CSV);
        settings.setMaxFileSizeMb(1);
        settings.setRotationEnabled(true);
        settings.setDatabaseName("csvrot");

        // CSV rows are far shorter than JSON, so more of them are needed to cross the 1MB limit.
        List<EventLogItem> largeBatch = java.util.stream.LongStream.rangeClosed(1, 20_000)
                .mapToObj(FileStorageTest::createItem)
                .toList();

        try (FileStorage storage = new FileStorage(settings, cursorFile, null)) {
            storage.writeEventLogDataAsync(largeBatch).join();
            storage.writeEventLogDataAsync(List.of(createItem(9998))).join();
            storage.writeEventLogDataAsync(List.of(createItem(9999))).join();
        }

        List<Path> dataFiles;
        try (Stream<Path> files = Files.list(tempDir)) {
            dataFiles = files.filter(p -> p.toString().endsWith(".csv")).sorted().toList();
        }
        assertEquals(2, dataFiles.size(), "rotation must produce a second CSV file");

        for (Path file : dataFiles) {
            long headers = Files.readAllLines(file).stream()
                    .filter(line -> line.startsWith("DateTime,TransactionStatus"))
                    .count();
            assertEquals(1L, headers, "exactly one header per file, but " + file.getFileName()
                    + " has " + headers);
        }
    }

    /** Records fsync calls, which are otherwise invisible, and their order relative to the cursor. */
    private static final class RecordingSyncer implements FileSyncer {
        private final List<String> events = new ArrayList<>();
        private int forceCount;
        private int dirForceCount;

        @Override
        public void force(FileChannel channel) {
            forceCount++;
            events.add("force");
        }

        @Override
        public void forceDirectory(Path directory) {
            dirForceCount++;
            events.add("forceDirectory");
        }
    }

    private Path findDataFile(String extension) throws Exception {
        try (Stream<Path> files = Files.list(tempDir)) {
            return files
                    .filter(p -> p.toString().endsWith(extension))
                    .filter(p -> !p.getFileName().toString().contains("cursor"))
                    .findFirst()
                    .orElseThrow();
        }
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
