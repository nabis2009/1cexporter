package com.onec.log.exporter.logstash;

import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LogstashCursorStorageTest {

    @TempDir
    Path tempDir;

    private Path cursorFile;
    private LogstashCursorStorage storage;

    @BeforeEach
    void setUp() {
        cursorFile = tempDir.resolve("cursor.json");
        storage = new LogstashCursorStorage(cursorFile);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    @Test
    void shouldSaveAndReadPosition() {
        EventLogPosition position = new EventLogPosition("24010100.lgp", 12345L, 678L, 42L);

        storage.savePositionSync(position);

        EventLogPosition result = storage.readPositionSync();

        assertNotNull(result);
        assertAll(
                () -> assertEquals(position.getFileName(), result.getFileName()),
                () -> assertEquals(position.getEndPosition(), result.getEndPosition()),
                () -> assertEquals(position.getLgfEndPosition(), result.getLgfEndPosition()),
                () -> assertEquals(position.getId(), result.getId())
        );
    }

    @Test
    void shouldSaveAndReadPositionAsync() throws Exception {
        EventLogPosition position = new EventLogPosition("24010101.lgp", 54321L, 987L, 99L);

        storage.savePositionAsync(position).get();

        EventLogPosition result = storage.readPositionAsync().get();

        assertNotNull(result);
        assertAll(
                () -> assertEquals(position.getFileName(), result.getFileName()),
                () -> assertEquals(position.getEndPosition(), result.getEndPosition())
        );
    }

    @Test
    void shouldReturnNullWhenFileDoesNotExist() {
        EventLogPosition result = storage.readPositionSync();

        assertNull(result);
    }

    @Test
    void shouldOverwriteExistingPosition() {
        EventLogPosition first = new EventLogPosition("first.lgp", 100L, 10L, 1L);
        EventLogPosition second = new EventLogPosition("second.lgp", 200L, 20L, 2L);

        storage.savePositionSync(first);
        storage.savePositionSync(second);

        EventLogPosition result = storage.readPositionSync();

        assertNotNull(result);
        assertEquals("second.lgp", result.getFileName());
        assertEquals(200L, result.getEndPosition());
    }

    @Test
    void shouldCreateParentDirectories() {
        Path nestedPath = tempDir.resolve("nested/deep/cursor.json");
        try (var nestedStorage = new LogstashCursorStorage(nestedPath)) {
            EventLogPosition position = new EventLogPosition("test.lgp", 100L, 10L, 1L);

            nestedStorage.savePositionSync(position);
            nestedStorage.flush();

            assertTrue(Files.exists(nestedPath));
            EventLogPosition result = nestedStorage.readPositionSync();
            assertNotNull(result);
            assertEquals("test.lgp", result.getFileName());
        }
    }

    @Test
    void shouldDeleteCursorFile() {
        EventLogPosition position = new EventLogPosition("test.lgp", 100L, 10L, 1L);
        storage.savePositionSync(position);
        storage.flush();
        assertTrue(Files.exists(cursorFile));

        boolean deleted = storage.delete();

        assertTrue(deleted);
        assertFalse(Files.exists(cursorFile));
    }

    @Test
    void shouldReturnFalseWhenDeletingNonExistentFile() {
        boolean deleted = storage.delete();

        assertFalse(deleted);
    }

    @Test
    void shouldHandleInvalidJsonGracefully() throws IOException {
        Files.writeString(cursorFile, "not a valid json");

        try (var quietStorage = new LogstashCursorStorage(cursorFile, NOPLogger.NOP_LOGGER)) {
            EventLogPosition result = quietStorage.readPositionSync();

            assertNull(result);
        }
    }

    @Test
    void shouldReturnCursorFilePath() {
        assertEquals(cursorFile, storage.getCursorFilePath());
    }

    @Test
    void shouldThrowWhenSavingNullPosition() {
        assertThrows(NullPointerException.class, () -> storage.savePositionSync(null));
    }

    @Test
    void shouldThrowWhenCreatedWithNullPath() {
        assertThrows(NullPointerException.class, () -> new LogstashCursorStorage(null));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void shouldLogWarningOnFlushToReadOnlyDirectory() throws IOException {
        Path readOnlyDir = tempDir.resolve("readonly");
        Files.createDirectories(readOnlyDir);
        Path readOnlyCursor = readOnlyDir.resolve("cursor.json");

        readOnlyDir.toFile().setReadOnly();
        try {
            boolean probeCreated = readOnlyDir.resolve("probe").toFile().createNewFile();
            if (probeCreated) {
                Files.deleteIfExists(readOnlyDir.resolve("probe"));
                readOnlyDir.toFile().setWritable(true);
                assumeTrue(false, "Skipped: running as root (file permissions not enforced)");
            }
        } catch (IOException _) {
            // Permission denied — permissions are enforced, test can proceed
        }
        try (var readOnlyStorage = new LogstashCursorStorage(readOnlyCursor, NOPLogger.NOP_LOGGER)) {
            EventLogPosition position = new EventLogPosition("test.lgp", 100L, 10L, 1L);

            readOnlyStorage.savePositionSync(position);
            readOnlyStorage.flush();

            assertFalse(Files.exists(readOnlyCursor), "Cursor file should not be created in read-only directory");
        } finally {
            readOnlyDir.toFile().setWritable(true);
        }
    }

    @Test
    void shouldBeThreadSafeUnderConcurrentReadWrite() throws Exception {
        int threads = 10;
        int operationsPerThread = 50;
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        AtomicReference<Exception> firstError = new AtomicReference<>();

        ExecutorService executor = Executors.newFixedThreadPool(threads);

        for (int t = 0; t < threads; t++) {
            int threadId = t;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < operationsPerThread; i++) {
                        if (threadId % 2 == 0) {
                            EventLogPosition pos = new EventLogPosition(
                                    "file-" + threadId + ".lgp", i * 100L, i * 10L, i);
                            storage.savePositionSync(pos);
                        } else {
                            EventLogPosition result = storage.readPositionSync();
                            if (result != null) {
                                assertNotNull(result.getFileName());
                                assertTrue(result.getEndPosition() >= 0);
                            }
                        }
                    }
                } catch (Exception e) {
                    firstError.compareAndSet(null, e);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "Threads did not complete in time");
        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));

        assertNull(firstError.get(), () -> "Unexpected error during concurrent access: " + firstError.get());

        EventLogPosition finalPosition = storage.readPositionSync();
        assertNotNull(finalPosition, "Should have a valid position after concurrent writes");
    }

    @Test
    void shouldWriteHumanReadableJson() throws IOException {
        EventLogPosition position = new EventLogPosition("test.lgp", 12345L, 678L, 42L);

        storage.savePositionSync(position);
        storage.flush();

        String content = Files.readString(cursorFile);
        assertTrue(content.contains("fileName"));
        assertTrue(content.contains("test.lgp"));
        assertTrue(content.contains("endPosition"));
        assertTrue(content.contains("12345"));
    }
}
