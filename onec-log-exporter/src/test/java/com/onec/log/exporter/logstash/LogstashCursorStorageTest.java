package com.onec.log.exporter.logstash;

import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.EventLogPosition;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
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

    /** Same configuration the storage writes with — see {@link #readFromDisk(Path)}. */
    private static final JsonMapper PROBE_MAPPER = ObjectMapperFactory.createDefault();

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

    /**
     * A flush that cannot write says so. The persister reads a normal return as "on disk", so a
     * swallowed failure was neither counted in {@code onec.log.cursor.failures} nor retried (#138).
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void flushToReadOnlyDirectoryThrows() throws IOException {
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

            assertThrows(LogstashStorageException.class, readOnlyStorage::flush,
                    "a flush that wrote nothing must not return as if the cursor were on disk");
            assertFalse(Files.exists(readOnlyCursor), "Cursor file should not be created in read-only directory");
            assertEquals(1L, readOnlyStorage.readPositionSync().getId(),
                    "failed flush must restore the position to pending (#151)");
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

    // === monotonicity (#9) ========================================================================

    /**
     * The durable cursor must never move backwards. Callers do hand over monotonic watermarks, but
     * the calls race: storages issue {@code savePositionAsync(p).thenRun(flush)} as two independent
     * async stages, and the watermark persister abandons an attempt on timeout and starts the next
     * one without waiting. A plain {@code set} let the straggler win.
     */
    @Test
    void savePositionSync_olderPositionDoesNotOverwriteNewer() {
        storage.savePositionSync(new EventLogPosition("f.lgp", 200L, 20L, 2L));
        storage.savePositionSync(new EventLogPosition("f.lgp", 100L, 10L, 1L));

        EventLogPosition result = storage.readPositionSync();

        assertNotNull(result);
        assertEquals(2L, result.getId(), "a stale position must not displace a newer one");
        assertEquals(200L, result.getEndPosition());
    }

    /**
     * Concurrent flushers must not reorder writes. The scheduler and writer threads both used to
     * claim the pending position outside the lock, so two of them could take P1 and P2, then acquire
     * the write lock in the opposite order and leave P1 on disk — a rollback with no error anywhere.
     *
     * <p>Sampling the file while the writers run is the point: asserting only on the final state
     * would pass even for an implementation that regresses in the middle and recovers at the end.
     */
    @Test
    void concurrentFlushes_neverRegressPersistedPosition() throws Exception {
        Path racyCursor = tempDir.resolve("racy-cursor.json");
        int writers = 6;
        int positionsPerWriter = 60;

        try (var racy = new LogstashCursorStorage(racyCursor, NOPLogger.NOP_LOGGER, null, 1, 1L, 1)) {
            var nextId = new java.util.concurrent.atomic.AtomicLong();
            var regression = new AtomicReference<String>();
            var sampling = new java.util.concurrent.atomic.AtomicBoolean(true);

            Thread sampler = new Thread(() -> {
                long highest = Long.MIN_VALUE;
                while (sampling.get()) {
                    EventLogPosition onDisk = readFromDisk(racyCursor);
                    if (onDisk != null) {
                        if (onDisk.getId() < highest) {
                            regression.compareAndSet(null,
                                    "cursor regressed from id " + highest + " to " + onDisk.getId());
                        }
                        highest = Math.max(highest, onDisk.getId());
                    }
                }
            });
            sampler.start();

            ExecutorService pool = Executors.newFixedThreadPool(writers);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(writers);
            for (int w = 0; w < writers; w++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < positionsPerWriter; i++) {
                            long id = nextId.incrementAndGet();
                            racy.savePositionSync(new EventLogPosition("f.lgp", id * 10, id, id));
                            racy.flush();
                        }
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "writers must finish");
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

            sampling.set(false);
            sampler.join(5_000);

            racy.flush();
            assertNull(regression.get(), regression.get());

            EventLogPosition finalPosition = readFromDisk(racyCursor);
            assertNotNull(finalPosition);
            assertEquals((long) writers * positionsPerWriter, finalPosition.getId(),
                    "the highest position must survive");
        }
    }

    /**
     * A position older than what is already on disk must not be written, even when it legitimately
     * becomes the pending value.
     *
     * <p>This is how a straggler used to roll the cursor back: a failed flush restored its position
     * with {@code compareAndSet(null, position)}, which answers "is pending empty?" rather than "is
     * this still newer than the durable cursor?". Once a newer position had already been written and
     * the pending slot drained, the restore succeeded and the next flush regressed the file.
     */
    @Test
    void staleFlushAfterNewerWriteDoesNotRegressCursor() {
        storage.savePositionSync(new EventLogPosition("f.lgp", 200L, 20L, 2L));
        storage.flush();
        assertEquals(2L, readFromDisk(cursorFile).getId());

        // Reaches the pending slot (it is empty), then must be rejected at write time.
        storage.savePositionSync(new EventLogPosition("f.lgp", 100L, 10L, 1L));
        storage.flush();

        assertEquals(2L, readFromDisk(cursorFile).getId(),
                "a position older than the durable cursor must never be written");
    }

    /**
     * A failed write must leave the position pending so a later flush can retry it — otherwise a
     * transient disk error silently drops the cursor update. The flush reports the failure, and the
     * position is pending by the time it does.
     *
     * <p>The failure is injected by pointing the cursor at an existing directory, which makes
     * {@code RandomAccessFile} throw deterministically: there is no way to hold the write lock from
     * outside a {@code ReentrantReadWriteLock}.
     */
    @Test
    void failedFlushKeepsPositionPendingForRetry() throws IOException {
        Path unwritable = tempDir.resolve("cursor-as-directory");
        Files.createDirectory(unwritable);

        try (var failing = new LogstashCursorStorage(unwritable, NOPLogger.NOP_LOGGER, null, 1, 1L, 3600)) {
            failing.savePositionSync(new EventLogPosition("f.lgp", 100L, 10L, 1L));
            assertThrows(LogstashStorageException.class, failing::flush);

            EventLogPosition pending = failing.readPositionSync();
            assertNotNull(pending, "a failed write must not discard the position");
            assertEquals(1L, pending.getId());

            // And a newer position still wins over the restored one.
            failing.savePositionSync(new EventLogPosition("f.lgp", 200L, 20L, 2L));
            assertEquals(2L, failing.readPositionSync().getId());
        }
    }

    /**
     * The final flush on close has nobody to report a failed write to: it logs it, and close still
     * completes — the executor and the flush scheduler are released either way.
     */
    @Test
    void closeLogsAFailedFinalFlushInsteadOfThrowing() throws IOException {
        Path unwritable = tempDir.resolve("cursor-as-directory");
        Files.createDirectory(unwritable);
        var failing = new LogstashCursorStorage(unwritable, NOPLogger.NOP_LOGGER, null, 1, 1L, 3600);
        failing.savePositionSync(new EventLogPosition("f.lgp", 100L, 10L, 1L));

        assertDoesNotThrow(failing::close);
    }

    /** Deleting the cursor means "export from scratch"; the monotonic guard must not veto that. */
    @Test
    void deleteResetsMonotonicGuard() {
        storage.savePositionSync(new EventLogPosition("f.lgp", 500L, 50L, 5L));
        storage.flush();
        assertEquals(5L, readFromDisk(cursorFile).getId());

        assertTrue(storage.delete());

        storage.savePositionSync(new EventLogPosition("f.lgp", 100L, 10L, 1L));
        storage.flush();

        EventLogPosition afterReset = readFromDisk(cursorFile);
        assertNotNull(afterReset, "a fresh run must be able to write the cursor again");
        assertEquals(1L, afterReset.getId());
    }

    /**
     * Reads the cursor straight off disk, bypassing the in-memory pending fast path.
     *
     * <p>A plain read-and-parse rather than a throwaway {@link LogstashCursorStorage} on purpose:
     * the sampler in {@link #concurrentFlushes_neverRegressPersistedPosition()} calls this in a busy
     * loop, and building a storage per iteration would start and stop a flush-scheduler thread
     * thousands of times over the run. On a loaded CI that cost dominates the loop and the sampler
     * barely samples — precisely in the middle of the race the test exists to observe.
     *
     * <p>Writes are in-place ({@code setLength(0)} then write), so a sample can land on an empty or
     * half-written file. That is a torn read, not a regression: return {@code null} so the sampler
     * skips it. Sequential callers never hit it — they read after a completed {@code flush()}.
     */
    private static EventLogPosition readFromDisk(Path path) {
        try {
            byte[] content = Files.readAllBytes(path);
            if (content.length == 0) {
                return null;
            }
            var doc = PROBE_MAPPER.readValue(content, LogstashCursorStorage.CursorDocument.class);
            return new EventLogPosition(doc.fileName(), doc.endPosition(), doc.lgfEndPosition(), doc.id());
        } catch (IOException | JacksonException _) {
            return null;
        }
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

    @Test
    void scheduledFlushSurvivesErrorAndPersistsOnNextTick() throws Exception {
        Path file = tempDir.resolve("error-recovery-cursor.json");
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var persisted = new CountDownLatch(1);
        try (var resilient = new LogstashCursorStorage(file, NOPLogger.NOP_LOGGER, null, 1, 10L, 1) {
            @Override
            void doSavePosition(EventLogPosition position) {
                if (attempts.incrementAndGet() == 1) {
                    throw new AssertionError("synthetic Error on first scheduled flush");
                }
                super.doSavePosition(position);
                persisted.countDown();
            }
        }) {
            resilient.savePositionSync(new EventLogPosition("24010100.lgp", 777L, 88L, 7L));

            assertTrue(persisted.await(10, TimeUnit.SECONDS),
                    "scheduled flush must keep running after Error and persist the restored pending position");
            EventLogPosition onDisk = readFromDisk(file);
            assertNotNull(onDisk);
            assertEquals(777L, onDisk.getEndPosition());
            assertEquals(7L, onDisk.getId());
        }
    }
}
