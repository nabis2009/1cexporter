package com.onec.log.exporter.spill;

import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DiskSpillWriterTest {

    @TempDir
    Path tempDir;

    private Path spillDir;
    private DiskSpillWriter writer;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        spillDir = tempDir.resolve("spill");
        metrics = new ExportMetrics(new SimpleMeterRegistry());
        writer = new DiskSpillWriter(spillDir, 10, "test", metrics);
    }

    @AfterEach
    void tearDown() {
        writer.close();
    }

    @Test
    void shouldWriteAndReadBatch() throws IOException {
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);

        writer.write(items);

        List<Path> files = writer.listSpillFiles();
        assertEquals(1, files.size());
        assertTrue(files.getFirst().getFileName().toString().startsWith("spill-"));
        assertTrue(files.getFirst().getFileName().toString().endsWith(".jsonl"));

        List<EventLogItem> readItems = writer.read(files.getFirst());
        assertEquals(5, readItems.size());
        assertEquals(items.getFirst().getEvent(), readItems.getFirst().getEvent());
    }

    /**
     * Exercises the directory-fsync path added after the atomic rename and asserts it does not
     * break a normal write: the spill file is created, non-empty and fully deserializable.
     *
     * <p>A true power-loss scenario (where the directory entry is lost without the fsync) is not
     * reproducible in a JVM unit test; durability at the file-visibility level is covered by
     * {@code SpillFsyncClickHouseE2ETest}. This guards against the fsync call throwing or
     * corrupting the write on the supported platforms.
     */
    @Test
    void shouldRemainReadableAfterDirectoryFsync() throws IOException {
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);

        writer.write(items);

        List<Path> files = writer.listSpillFiles();
        assertEquals(1, files.size());
        Path spillFile = files.getFirst();
        assertTrue(Files.size(spillFile) > 0, "spill file must not be empty after fsync");
        assertEquals(5, writer.read(spillFile).size());
    }

    @Test
    void shouldCreateSpillDirectory() throws IOException {
        assertFalse(Files.exists(spillDir));

        writer.write(TestDataGenerator.generateBatch(1));

        assertTrue(Files.exists(spillDir));
    }

    @Test
    void shouldWriteMultipleBatches() throws IOException {
        writer.write(TestDataGenerator.generateBatch(3));
        writer.write(TestDataGenerator.generateBatch(2));

        List<Path> files = writer.listSpillFiles();
        assertEquals(2, files.size());
    }

    @Test
    void shouldReturnFilesSortedByName() throws IOException {
        writer.write(TestDataGenerator.generateBatch(1));
        writer.write(TestDataGenerator.generateBatch(1));
        writer.write(TestDataGenerator.generateBatch(1));

        List<Path> files = writer.listSpillFiles();
        assertEquals(3, files.size());

        for (int i = 0; i < files.size() - 1; i++) {
            assertTrue(files.get(i).getFileName().toString()
                    .compareTo(files.get(i + 1).getFileName().toString()) < 0);
        }
    }

    @Test
    void shouldDeleteSpillFile() throws IOException {
        writer.write(TestDataGenerator.generateBatch(1));
        List<Path> files = writer.listSpillFiles();
        assertEquals(1, files.size());

        writer.delete(files.getFirst());

        assertEquals(0, writer.listSpillFiles().size());
    }

    @Test
    void shouldDropBatchWhenSizeLimitExceeded() throws IOException {
        var registry = new SimpleMeterRegistry();
        var metricsLocal = new ExportMetrics(registry);
        try (var smallWriter = new DiskSpillWriter(spillDir, 1, "test", metricsLocal)) {
            List<EventLogItem> batch = TestDataGenerator.generateBatch(100);

            // Fill buffer with small batches until one gets dropped
            int writtenCount = 0;
            for (int i = 0; i < 1000; i++) {
                try {
                    smallWriter.write(batch);
                    writtenCount++;
                } catch (SpillBufferFullException _) {
                    break;
                }
            }
            assertTrue(writtenCount > 0, "Should have written at least one batch");

            // Total size must not exceed the 1MB limit
            assertTrue(smallWriter.getPendingBytes() <= 1024L * 1024L,
                    "Total size should not exceed 1MB limit, but was " + smallWriter.getPendingBytes());

            int filesBefore = smallWriter.getPendingFileCount();

            // Subsequent attempt must throw SpillBufferFullException
            SpillBufferFullException ex = assertThrows(SpillBufferFullException.class,
                    () -> smallWriter.write(batch),
                    "write() should throw when buffer is full");
            assertEquals(batch.size(), ex.getDroppedCount());

            assertEquals(filesBefore, smallWriter.getPendingFileCount(),
                    "File count should not increase after exceeding size limit");

            var droppedCounter = registry.find("onec.log.events.spill.dropped")
                    .tag("destination", "test").counter();
            assertNotNull(droppedCounter, "Dropped metric should be recorded");
            assertTrue(droppedCounter.count() > 0, "Dropped count should be > 0");
        }
    }

    @Test
    void shouldNotExceedSizeLimitWhenBatchPushesOver() throws IOException {
        var registry = new SimpleMeterRegistry();
        var metricsLocal = new ExportMetrics(registry);
        try (var smallWriter = new DiskSpillWriter(spillDir, 1, "test", metricsLocal)) {
            // Write a small batch that fits within 1MB
            List<EventLogItem> smallBatch = TestDataGenerator.generateBatch(100);
            smallWriter.write(smallBatch);
            long sizeAfterFirst = smallWriter.getPendingBytes();
            assertTrue(sizeAfterFirst > 0, "First batch should be written");
            assertTrue(sizeAfterFirst <= 1024L * 1024L, "First batch should fit within limit");

            // Write a very large batch that would push over the limit
            List<EventLogItem> largeBatch = TestDataGenerator.generateBatch(10000);
            long pendingBefore = smallWriter.getPendingBytes();
            int filesBefore = smallWriter.getPendingFileCount();

            SpillBufferFullException ex = assertThrows(SpillBufferFullException.class,
                    () -> smallWriter.write(largeBatch),
                    "write() should throw when batch would exceed limit");
            assertEquals(largeBatch.size(), ex.getDroppedCount());

            // Large batch should be dropped — size must not exceed the limit
            assertEquals(pendingBefore, smallWriter.getPendingBytes(),
                    "Pending bytes should not change when batch is dropped");
            assertEquals(filesBefore, smallWriter.getPendingFileCount(),
                    "File count should not change when batch is dropped");

            var droppedCounter = registry.find("onec.log.events.spill.dropped")
                    .tag("destination", "test").counter();
            assertNotNull(droppedCounter, "Dropped metric should be recorded");
            assertEquals(10000.0, droppedCounter.count(), "All items from large batch should be dropped");
        }
    }

    @Test
    void shouldSkipEmptyList() throws IOException {
        writer.write(List.of());
        assertEquals(0, writer.getPendingFileCount());
    }

    @Test
    void shouldThrowOnNullItems() {
        assertThrows(NullPointerException.class, () -> writer.write(null));
    }

    @Test
    void shouldThrowOnNullSpillDirectory() {
        assertThrows(NullPointerException.class,
                () -> new DiskSpillWriter(null, 10, "test", null));
    }

    @Test
    void shouldThrowOnInvalidMaxSize() {
        assertThrows(IllegalArgumentException.class,
                () -> new DiskSpillWriter(spillDir, 0, "test", null));
        assertThrows(IllegalArgumentException.class,
                () -> new DiskSpillWriter(spillDir, -1, "test", null));
    }

    @Test
    void shouldThrowWhenClosed() {
        writer.close();
        List<EventLogItem> items = TestDataGenerator.generateBatch(1);
        assertThrows(IllegalStateException.class, () -> writer.write(items));
    }

    @Test
    void shouldReturnCorrectPendingFileCount() throws IOException {
        assertEquals(0, writer.getPendingFileCount());

        writer.write(TestDataGenerator.generateBatch(1));
        assertEquals(1, writer.getPendingFileCount());

        writer.write(TestDataGenerator.generateBatch(1));
        assertEquals(2, writer.getPendingFileCount());
    }

    @Test
    void shouldReturnCorrectPendingBytes() throws IOException {
        assertEquals(0L, writer.getPendingBytes());

        writer.write(TestDataGenerator.generateBatch(5));
        assertTrue(writer.getPendingBytes() > 0);
    }

    @Test
    void shouldReturnEmptyListWhenDirectoryDoesNotExist() throws IOException {
        assertEquals(List.of(), writer.listSpillFiles());
    }

    @Test
    void shouldHandleAtomicWriteCorrectly() throws IOException {
        writer.write(TestDataGenerator.generateBatch(3));

        List<Path> files = writer.listSpillFiles();
        assertEquals(1, files.size());
        assertFalse(files.getFirst().getFileName().toString().endsWith(".tmp"));

        List<String> lines = Files.readAllLines(files.getFirst());
        assertEquals(3, lines.size());
    }

    @Test
    void shouldBeThreadSafe() throws InterruptedException {
        int threadCount = 10;
        int batchesPerThread = 5;
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);

        try (ExecutorService executor = Executors.newFixedThreadPool(threadCount)) {
            for (int t = 0; t < threadCount; t++) {
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        for (int i = 0; i < batchesPerThread; i++) {
                            writer.write(TestDataGenerator.generateBatch(2));
                        }
                    } catch (Exception e) {
                        fail("Thread failed: " + e.getMessage());
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            startLatch.countDown();
            assertTrue(doneLatch.await(30, TimeUnit.SECONDS));

            assertEquals(threadCount * batchesPerThread, writer.getPendingFileCount());
        }
    }

    @Test
    void shouldWorkWithNullMetrics() throws IOException {
        try (var noMetricsWriter = new DiskSpillWriter(spillDir, 10, "test", null)) {
            noMetricsWriter.write(TestDataGenerator.generateBatch(3));
            assertEquals(1, noMetricsWriter.getPendingFileCount());
        }
    }

    @ParameterizedTest
    @CsvSource({
            "spill-1711500000000-1.jsonl, 1711500000000",
            "spill-0-99.jsonl, 0",
            "spill-abc-1.jsonl, -1",
            "spill-.jsonl, -1",
            "spill-1711500000000.jsonl, -1",
            "x-1.jsonl, -1"
    })
    void extractTimestamp_shouldParseCorrectly(String fileName, long expected) {
        Path path = Path.of(fileName);
        assertEquals(expected, DiskSpillWriter.extractTimestamp(path));
    }

    @Test
    void shouldRecordSpilledMetric() throws IOException {
        var registry = new SimpleMeterRegistry();
        var metricsLocal = new ExportMetrics(registry);
        try (var metricsWriter = new DiskSpillWriter(spillDir, 10, "test-dest", metricsLocal)) {
            metricsWriter.write(TestDataGenerator.generateBatch(7));

            var counter = registry.find("onec.log.events.spilled")
                    .tag("destination", "test-dest").counter();
            assertNotNull(counter);
            assertEquals(7.0, counter.count());
        }
    }
}
