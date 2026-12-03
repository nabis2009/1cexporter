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
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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

    /**
     * Red if the commit notification is moved after {@code Files.move}: the listener would then see a
     * file that replay could already have consumed. This asserts the ordering directly — inside the
     * callback the directory must not yet contain the file, and after {@code write} it must. No
     * threads and no sleeps: the callback runs on the writing thread, before the write lock, so
     * calling {@code listSpillFiles()} (read lock) from it cannot deadlock.
     */
    @Test
    void write_notifiesBeforeFileIsVisible() throws IOException {
        List<Integer> visibleDuringCallback = new java.util.ArrayList<>();
        List<Path> aborted = new java.util.ArrayList<>();
        writer.setCommitListener(new SpillCommitListener() {
            @Override
            public void onSpillCommitting(Path spillFile) {
                try {
                    visibleDuringCallback.add(writer.listSpillFiles().size());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }

            @Override
            public void onSpillAborted(Path spillFile) {
                aborted.add(spillFile);
            }
        });

        writer.write(TestDataGenerator.generateBatch(3));

        assertEquals(List.of(0), visibleDuringCallback, "во время уведомления файла ещё не должно быть видно");
        assertEquals(1, writer.listSpillFiles().size());
        assertTrue(aborted.isEmpty(), "успешный коммит не должен сообщать об отмене");
    }

    /**
     * Red if the abort notification is dropped, or made conditional on the returned size instead of
     * an explicit flag: a commit that never happened must retract the claim, otherwise the
     * coordinator keeps an entry for a file that will never appear and only the TTL purge clears it.
     *
     * <p>The failure is injected by deleting the temp file from inside the notification — the one
     * point that is guaranteed to sit between "claim taken" and "file renamed into place". The
     * post-write capacity check would be the production path here, but it cannot be reached
     * deterministically: the 1 KB/item estimate is larger than the real serialized size, so the
     * pre-write check always fires first.
     */
    @Test
    void write_failedCommit_reportsAbort() {
        List<Path> aborted = new java.util.ArrayList<>();
        writer.setCommitListener(new SpillCommitListener() {
            @Override
            public void onSpillCommitting(Path spillFile) {
                try (var stream = Files.newDirectoryStream(spillDir, "*.tmp")) {
                    for (Path tmp : stream) {
                        Files.delete(tmp);
                    }
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }

            @Override
            public void onSpillAborted(Path spillFile) {
                aborted.add(spillFile);
            }
        });

        assertThrows(IOException.class, () -> writer.write(TestDataGenerator.generateBatch(3)));

        assertEquals(1, aborted.size(), "несостоявшийся коммит обязан сообщить об отмене");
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
    void concurrentWritesDoNotOvershootTheSoftLimitPerWriter() throws Exception {
        // Serialization and both fsyncs now run outside the write lock, so N threads can be inside
        // write() at once. Capacity is therefore reserved under the lock (reservedBytes) — without it
        // every thread would pass the same check against a stale currentSizeBytes and the documented
        // "overshoot at most one batch" would become "overshoot N batches".
        var registry = new SimpleMeterRegistry();
        var metricsLocal = new ExportMetrics(registry);
        int threads = 8;

        try (var smallWriter = new DiskSpillWriter(spillDir, 1, "test", metricsLocal);
             var pool = java.util.concurrent.Executors.newFixedThreadPool(threads)) {
            List<EventLogItem> batch = TestDataGenerator.generateBatch(200);
            var start = new java.util.concurrent.CountDownLatch(1);
            var done = new java.util.concurrent.CountDownLatch(threads);

            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int n = 0; n < 20; n++) {
                            try {
                                smallWriter.write(batch);
                            } catch (SpillBufferFullException _) {
                                return;
                            }
                        }
                    } catch (Exception _) {
                        // recorded through the assertions below
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS), "writers must finish");

            long limit = 1024L * 1024L;
            long onDisk = smallWriter.listSpillFiles().stream()
                    .mapToLong(f -> {
                        try {
                            return java.nio.file.Files.size(f);
                        } catch (IOException _) {
                            return 0L;
                        }
                    }).sum();

            // One batch of overshoot is documented and accepted; N batches would not be.
            long oneBatchAllowance = 512L * 1024L;
            assertTrue(onDisk <= limit + oneBatchAllowance,
                    "concurrent writers overshot the soft limit: " + onDisk + " > " + limit
                            + " + one batch");

            assertEquals(onDisk, smallWriter.getPendingBytes(),
                    "the accounted size must match what is actually on disk — a leaked reservation "
                            + "would permanently lower usable capacity");
        }
    }

    @Test
    void noTempFilesRemainAfterWrites() throws IOException {
        // The temp file is cleaned up by writeAtomically itself, including on the four IOException
        // paths; a caller-side cleanup could not cover a throw that never returned the path.
        writer.write(TestDataGenerator.generateBatch(10));

        try (var files = java.nio.file.Files.list(spillDir)) {
            assertTrue(files.noneMatch(f -> f.getFileName().toString().endsWith(".tmp")),
                    "no .tmp files may be left behind");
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

    /**
     * GitLab #124, #113: a spill is written on behalf of whoever completed the storage's failed future, and
     * that can be a thread interrupted a moment ago — the exporter's writer thread after its forced
     * shutdown, a storage executor thread after {@code shutdownNow()}. Red before the fix: the temp file's
     * {@code FileChannel} closed itself on the first write ({@code ClosedByInterruptException}), and the
     * batch was lost. The interrupt belongs to the caller, so it must still be set when the write returns.
     */
    @Test
    void write_onInterruptedThread_spillsBatchAndKeepsInterrupt() throws IOException {
        List<EventLogItem> batch = TestDataGenerator.generateBatch(3);

        Path file;
        boolean interruptedAfterWrite;
        Thread.currentThread().interrupt();
        try {
            file = writer.write(batch);
        } finally {
            // Cleared here so the flag never leaks into the next test on this thread.
            interruptedAfterWrite = Thread.interrupted();
        }

        assertEquals(3, writer.read(file).size(), "батч лежит в буфере целиком");
        assertTrue(interruptedAfterWrite, "запись в буфер не снимает флаг прерывания вызывающего");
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

    // --- 2.9 (#53): сдвиг порядкового номера нужен усыновлению легаси-каталога при занятом имени.

    @Test
    void shiftSequence_keepsTheTimestampAndMovesOnlyTheSequence() {
        assertEquals("spill-1711500000000-8.jsonl",
                DiskSpillWriter.shiftSequence("spill-1711500000000-7.jsonl", 1));
        assertEquals(1711500000000L,
                DiskSpillWriter.extractTimestamp(
                        Path.of(DiskSpillWriter.shiftSequence("spill-1711500000000-7.jsonl", 3))),
                "TTL считается из имени, поэтому метка времени обязана пережить переименование");
    }

    @Test
    void shiftSequence_returnsNullForNamesOutsideTheScheme() {
        assertNull(DiskSpillWriter.shiftSequence("spill-7.jsonl", 1));
        assertNull(DiskSpillWriter.shiftSequence("spill-1000-abc.jsonl", 1));
        assertNull(DiskSpillWriter.shiftSequence("other-1000-7.jsonl", 1));
        assertNull(DiskSpillWriter.shiftSequence("spill-1000-7.txt", 1));
        assertNull(DiskSpillWriter.shiftSequence("spill-1000-7.jsonl.tmp", 1));
    }

    @Test
    void shiftSequence_preservesReleasedMarker() {
        assertEquals("spill-1711500000000-8-released.jsonl",
                DiskSpillWriter.shiftSequence("spill-1711500000000-7-released.jsonl", 1));
    }

    @Test
    void constructor_seedsSequencePastReleasedFile() throws IOException {
        Path seedDir = spillDir.resolve("released-seed");
        Files.createDirectories(seedDir);
        Files.writeString(seedDir.resolve("spill-1711500000000-42-released.jsonl"), "{}\n");

        try (var seededWriter = new DiskSpillWriter(seedDir, 10, "test", null)) {
            Path written = seededWriter.write(TestDataGenerator.generateBatch(1));
            SpillFileName parsed = SpillFileName.parse(written).orElseThrow();
            assertEquals(43L, parsed.sequence(),
                    "засев последовательности обязан учитывать файлы с меткой -released (#121)");
        }
    }

    // --- 2.9 (#56): осиротевшие spill-*.jsonl.tmp.

    /** Кладёт в каталог спилла .tmp-файл с заданным возрастом; возвращает его путь. */
    private Path writeTempFile(long ageMillis, int seq, int sizeBytes) throws IOException {
        Files.createDirectories(spillDir);
        Path tmp = spillDir.resolve(
                "spill-" + (System.currentTimeMillis() - ageMillis) + "-" + seq + ".jsonl.tmp");
        Files.write(tmp, new byte[sizeBytes]);
        return tmp;
    }

    /**
     * Красный на коде до #56: снос сирот отсутствовал вовсе, и .tmp переживал любую уборку.
     *
     * <p>TTL здесь выключен намеренно ({@code ttlHours = 0}): снос мусора не должен зависеть от
     * политики удержания данных — оператор, отключивший TTL, просил не выбрасывать свои события, а
     * не свой мусор.
     */
    @Test
    void cleanup_sweepsOrphanedTempFile() throws IOException {
        Path orphan = writeTempFile(TimeUnit.HOURS.toMillis(25), 1, 4096);

        writer.cleanup(0, false);

        assertFalse(Files.exists(orphan),
                "осиротевший .tmp не виден ни replay, ни TTL, ни бюджету — его обязана убрать уборка");
    }

    /**
     * Страж, а не красный тест: сноса до #56 не было вовсе, так что сегодня он зелёный по
     * тривиальной причине. Ловит он противоположный класс дефекта — подметание, потерявшее
     * возрастной фильтр и убивающее чужую запись в полёте. Мутация «снести все .tmp» роняет и
     * {@link #cleanup_publishesTempFileBytes()} (снесённый файл не даёт байт), но только здесь
     * падение указывает на убитую запись, а не на замолчавший учёт.
     */
    @Test
    void cleanup_keepsRecentTempFile() throws IOException {
        Path live = writeTempFile(TimeUnit.HOURS.toMillis(1), 1, 2048);

        writer.cleanup(0, false);

        assertTrue(Files.exists(live),
                "свежий .tmp неотличим от записи в полёте — его снос убивает чужой батч");
    }

    /**
     * Второй половине приёмочного критерия — «перестал быть невидимым» — нужен свой тест: снос и
     * учёт ломаются разными правками. Файл здесь свежий, то есть сноса не будет: место занято, а
     * замолчать его всё равно нельзя.
     */
    @Test
    void cleanup_publishesTempFileBytes() throws IOException {
        writeTempFile(TimeUnit.HOURS.toMillis(1), 1, 2048);

        writer.cleanup(0, false);

        assertEquals(2048L, writer.getTempFileBytes(),
                "занятое .tmp место обязано быть видно, даже когда сносить его ещё нельзя");
    }

    /**
     * Страж против варианта «просто учесть .tmp в замере каталога»: неосвобождаемые байты в
     * бюджете делают evictOldestEntries несходящимся, и вытеснение сносит реальные непроигранные
     * файлы. Сирота здесь свежий — то есть худший случай: подмести его нельзя, а бюджет он отравить
     * не должен (ADR-0005).
     */
    @Test
    void cleanup_tempFileBytesDoNotPoisonTheEvictionBudget() throws IOException {
        writer.write(TestDataGenerator.generateBatch(100));
        writer.close();
        List<Path> realFiles = writer.listSpillFiles();
        assertEquals(1, realFiles.size(), "нужен ровно один реальный spill-файл");

        writeTempFile(TimeUnit.HOURS.toMillis(1), 99, 2 * 1024 * 1024);

        // Писатель строится ПОСЛЕ появления сироты: initCurrentSize засеивает бюджет одним обходом
        // каталога, и отравление зашло бы именно там.
        try (var tightWriter = new DiskSpillWriter(spillDir, 1, "test", metrics)) {
            tightWriter.cleanup(0, true);

            assertTrue(Files.exists(realFiles.getFirst()),
                    "вытеснение не должно трогать данные из-за байт, которые оно не может освободить");
        }
    }

    // --- файл, который уборка не смогла удалить.

    /**
     * Кладёт в каталог спилла то, что уборка видит как spill-файл, но удалить не может: непустой
     * каталог под его именем. {@code deleteIfExists} на нём бросает {@code DirectoryNotEmptyException}
     * и под root — права каталога root'у не писаны, а maven-джоба CI идёт от root.
     */
    private Path undeletableSpillEntry(long ageMillis, int seq) throws IOException {
        Path entry = spillDir.resolve(
                "spill-" + (System.currentTimeMillis() - ageMillis) + "-" + seq + ".jsonl");
        Files.createDirectories(entry);
        Files.writeString(entry.resolve("keep"), "x");
        return entry;
    }

    /**
     * Красный до правки: TTL засчитывал файл удалённым, даже когда удалить его не удалось, и потом на
     * каждом проходе снова — {@code spill.evicted} рос по одному и тому же файлу раз в интервал replay.
     * Тот же проход удаляет другой файл: итог не пуст, и байты неудачного удаления, попади они в итог,
     * были бы видны в {@code freedBytes}.
     */
    @Test
    void cleanup_doesNotCountFileItCouldNotDeleteByTtl() throws IOException {
        Path stuck = undeletableSpillEntry(TimeUnit.HOURS.toMillis(2), 1);
        Path expired = Files.writeString(spillDir.resolve(
                "spill-" + (System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)) + "-2.jsonl"), "{}\n");
        long expiredBytes = Files.size(expired);

        DiskSpillWriter.CleanupResult result = writer.cleanup(1, false);

        assertTrue(Files.exists(stuck), "предпосылка: удалить его уборка не смогла");
        assertTrue(Files.size(stuck) > 0, "предпосылка: у неудалённой записи есть байты, которые можно вернуть");
        assertFalse(Files.exists(expired), "предпосылка: другой файл удалён");
        assertEquals(1, result.deletedByTtl(), "файл, оставшийся на диске, в счёт удалённых не идёт");
        assertEquals(expiredBytes, result.freedBytes(), "и его байты тоже");
    }

    /** То же для вытеснения: неудалённый файл не засчитан, и вытеснение переходит к следующему. */
    @Test
    void cleanup_doesNotCountFileItCouldNotEvict() throws IOException {
        Path stuck = undeletableSpillEntry(TimeUnit.MINUTES.toMillis(2), 1);
        Path real = spillDir.resolve(
                "spill-" + (System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(1)) + "-2.jsonl");
        Files.write(real, new byte[2 * 1024 * 1024]);

        try (var tightWriter = new DiskSpillWriter(spillDir, 1, "test", metrics)) {
            DiskSpillWriter.CleanupResult result = tightWriter.cleanup(0, true);

            assertTrue(Files.exists(stuck), "предпосылка: удалить его вытеснение не смогло");
            assertTrue(Files.size(stuck) > 0, "предпосылка: у неудалённой записи есть байты, которые можно вернуть");
            assertFalse(Files.exists(real), "вытеснение обязано дойти до следующего файла");
            assertEquals(1, result.deletedByEviction(), "в счёт идёт только удалённый файл");
            assertEquals(2 * 1024 * 1024, result.freedBytes(), "и байты — только его");
        }
    }

    /**
     * Счётчик неудачных попыток замера — вместо {@link DiskSpillWriter.DirectorySizer}, отдающего
     * сбой. Настоящими средствами ФС это состояние не воспроизводится: права каталога root'у не
     * писаны (а maven-джоба CI идёт от root), а путь-не-каталог ломает заодно и запись, тогда как
     * нужен ровно обратный расклад — листинг не работает, запись работает.
     *
     * <p>Как установлена краснота. Дословно «на коде до #61» тест не гоняется: он опирается на шов
     * {@code DirectorySizer}, которого там нет, — не компилируется. Поэтому целевой дефект
     * воспроизводится мутацией нового кода: снять тик {@code recordSpillSizeUnconfirmed} в
     * {@code measureAndLatch}, и тест падает — неудачный замер снова не оставляет следа нигде, кроме
     * WARN, а бюджет молча недосчитывает то, что лежало в каталоге до рождения писателя.
     */
    @Test
    void newWriter_countsTheFailureToEstablishItsSizeBaseline() {
        var registry = new SimpleMeterRegistry();
        var ownMetrics = new ExportMetrics(registry);

        try (var blindWriter = new DiskSpillWriter(spillDir, 10, "test", ownMetrics, null,
                () -> { throw new IOException("listing broken"); })) {

            assertEquals(0L, blindWriter.getPendingBytes(),
                    "не сумев померить каталог, писатель не имеет права выдумывать размер");
            var counter = registry.find("onec.log.spill.size.unconfirmed")
                    .tag("destination", "test").counter();
            assertNotNull(counter, "неподтверждённый размер обязан быть виден в метриках, а не только в WARN");
            assertEquals(1.0, counter.count(),
                    "одна неудачная попытка при конструировании — один тик");
        }
    }

    /**
     * Первое окно — от конструктора до первого тика replay (по умолчанию 30 с) — единственное, где
     * пересчёта нет вообще, и оно же то самое, в котором идёт залповая запись: спиллим потому, что
     * хранилище только что легло. Поэтому первая же запись обязана перемерить каталог, а не ждать
     * replay.
     *
     * <p>Как установлена краснота: мутацией — убрать вызов {@code retrySizingIfDue()} из
     * {@code reserve()}, и замер снова делается только в конструкторе и в
     * {@code recalculateSize()}. Тест падает по целевому признаку: в бюджете остаётся один
     * записанный батч вместо батча плюс базовой линии, то есть только записанное самим писателем, а
     * лежавшие там до него 4 МиБ остаются невидимыми. Точный размер батча зависит от сериализации
     * {@code TestDataGenerator} и поэтому ни здесь, ни в ассерте не назван.
     */
    @Test
    void firstWriteAfterAFailedBaseline_reMeasuresTheDirectory() throws IOException {
        long baseline = 4L * 1024 * 1024;
        var sizer = new ScriptedSizer(baseline, 1);

        try (var blindWriter = new DiskSpillWriter(spillDir, 10, "test", metrics, null, sizer)) {
            blindWriter.write(TestDataGenerator.generateBatch(10));

            assertTrue(blindWriter.getPendingBytes() > baseline,
                    "после досчёта бюджет обязан включать и то, что уже лежало в каталоге (" + baseline
                            + " байт), и только что записанное, но там " + blindWriter.getPendingBytes());
        }
    }

    /**
     * Досчёт не должен превращать больную ФС в листинг на каждый батч. Порог — одна попытка на
     * интервал; в пределах интервала сколько бы батчей ни пришло, обход каталога один.
     *
     * <p>Красный с другой стороны, чем предыдущий тест: та же мутация (убрать
     * {@code retrySizingIfDue()}) оставляет один замер вместо двух.
     *
     * <p>Проверяет только половину порога — что лишних замеров нет. Обратную половину, что по
     * истечении интервала замер таки происходит, проверить нечем: {@code System.currentTimeMillis()}
     * вшит в {@code retrySizingIfDue}, шва под часы нет и заводить его ради одного теста не стали.
     */
    @Test
    void repeatedWritesWithABrokenListing_reMeasureAtMostOncePerInterval() throws IOException {
        var alwaysFails = new ScriptedSizer(0L, ScriptedSizer.NEVER_RECOVERS);

        try (var blindWriter = new DiskSpillWriter(spillDir, 10, "test", metrics, null, alwaysFails)) {
            for (int i = 0; i < 5; i++) {
                blindWriter.write(TestDataGenerator.generateBatch(1));
            }

            assertEquals(2, alwaysFails.attempts(),
                    "замеров должно быть ровно два: при конструировании и один досчёт на интервал");
        }
    }

    /**
     * Обратная сторона {@code sizeConfirmed}: защёлка одноразовая. Позже упавший
     * {@code recalculateSize()} — это «давно не сверялся», а не «не знаю точку отсчёта»: значение
     * остаётся верным, оно поддерживается инкрементально. Тикать счётчиком здесь значит превратить
     * серию в «на ФС икнуло» вместо «бюджет сейчас недосчитывает».
     *
     * <p>Как установлена краснота: мутацией — дописать {@code sizeConfirmed.set(false)} в
     * {@code catch} внутри {@code measureAndLatch}, то есть сделать защёлку двусторонней.
     */
    @Test
    void recalculationFailureAfterAConfirmedBaseline_isNotCountedAsUnconfirmed() {
        var registry = new SimpleMeterRegistry();
        var ownMetrics = new ExportMetrics(registry);
        var failsAfterFirst = new ScriptedSizer(0L, 0);

        try (var confirmedWriter = new DiskSpillWriter(spillDir, 10, "test", ownMetrics, null, failsAfterFirst)) {
            failsAfterFirst.breakFromNowOn();
            // Две подряд, а не одна: защёлка, снимаемая поздним сбоем, на ПЕРВОМ сбое ведёт себя
            // неотличимо от одноразовой (обе видят wasConfirmed=true и молчат). Отличаются они на
            // втором — снятая защёлка засчитала бы его как «не знаю точку отсчёта».
            confirmedWriter.recalculateSize();
            confirmedWriter.recalculateSize();

            assertNull(registry.find("onec.log.spill.size.unconfirmed")
                            .tag("destination", "test").counter(),
                    "после подтверждённой точки отсчёта неудачная сверка — другое состояние");
        }
    }

    /**
     * Вторая половина наблюдаемости из критериев приёмки #61: счётчик говорит «сейчас не
     * подтверждено», но насколько бюджет недоприменялся, знает только запись о закрытии защёлки.
     * Без неё оператор видит факт, но не масштаб, и не может ответить на единственный вопрос,
     * который его волнует, — вылез ли буфер за том.
     *
     * <p>Ассерт именно на разность, а не на {@code actual}: писатель пишет вслепую до того, как
     * замер удался, поэтому {@code tracked} к моменту закрытия защёлки не ноль, и разность —
     * единственное число в записи, которого нет ни в одном из двух других полей. Ассерт на
     * {@code actual} прошёл бы и без разности в сообщении, то есть проверял бы не то.
     *
     * <p>Как установлена краснота, двумя мутациями: понизить запись до DEBUG; убрать из неё
     * {@code actual - tracked}. Обе роняют тест.
     */
    @Test
    void latchClosing_reportsHowMuchTheBudgetHadBeenUnderCounting() throws IOException {
        long baseline = 4L * 1024 * 1024;
        var logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger("spill-baseline-info-test");
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);

        long writtenBlind;
        // Два сбоя: конструктор и досчёт первой записи. Батч уходит на диск с неподтверждённой
        // точкой отсчёта, поэтому tracked к моменту третьего — удачного — замера уже не ноль.
        try (var blindWriter = new DiskSpillWriter(spillDir, 10, "test", metrics, logger,
                new ScriptedSizer(baseline, 2))) {
            blindWriter.write(TestDataGenerator.generateBatch(10));
            writtenBlind = blindWriter.getPendingBytes();
            blindWriter.recalculateSize();
        } finally {
            logger.detachAppender(appender);
        }

        assertTrue(writtenBlind > 0, "батч обязан был уйти на диск вслепую, иначе разность вырождается");
        var closing = appender.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.INFO)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("baseline established"))
                .findFirst();

        assertTrue(closing.isPresent(),
                "закрытие защёлки обязано быть в логе: " + appender.list);
        assertTrue(closing.get().contains("under-counted by " + (baseline - writtenBlind)),
                "запись обязана нести величину недосчёта, а не только факт: " + closing.get());
    }

    /**
     * Замер, отдающий {@code size} после {@code failuresBeforeSuccess} сбоев подряд, и считающий
     * обращения. {@code breakFromNowOn()} ломает его снова — для проверки поздних сбоев.
     */
    private static final class ScriptedSizer implements DiskSpillWriter.DirectorySizer {
        /** Число сбоев, которого не хватит ни одному тесту: «ломается всегда». */
        static final int NEVER_RECOVERS = Integer.MAX_VALUE;

        private final long size;
        private int remainingFailures;
        private int attempts;

        ScriptedSizer(long size, int failuresBeforeSuccess) {
            this.size = size;
            this.remainingFailures = failuresBeforeSuccess;
        }

        void breakFromNowOn() {
            remainingFailures = NEVER_RECOVERS;
        }

        int attempts() {
            return attempts;
        }

        @Override
        public long measure() throws IOException {
            attempts++;
            if (remainingFailures > 0) {
                remainingFailures--;
                throw new IOException("listing broken");
            }
            return size;
        }
    }

    /**
     * Quarantine takes a file out of everything the buffer counts — replay's listing, the budget, and
     * the periodic re-measure — while keeping its name, which TTL reads the age from (ADR-0008).
     */
    @Test
    void quarantine_movesFileOutOfBufferAndBudgetKeepingName() throws IOException {
        Path file = writer.write(TestDataGenerator.generateBatch(5));
        assertTrue(writer.getPendingBytes() > 0);

        Path quarantined = writer.quarantine(file, false);

        assertEquals(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY).resolve(file.getFileName()),
                quarantined);
        assertTrue(Files.exists(quarantined));
        assertFalse(Files.exists(file));
        assertEquals(List.of(), writer.listSpillFiles());
        assertEquals(0L, writer.getPendingBytes());
        writer.recalculateSize();
        assertEquals(0L, writer.getPendingBytes(), "the re-measure must not pull quarantine back in");
        assertEquals(List.of(quarantined), writer.listQuarantineFiles());
        assertEquals(1, writer.getQuarantineFileCount());
        assertEquals(Files.size(quarantined), writer.getQuarantineBytes());
    }

    @Test
    void quarantine_refusesToOverwriteSameNamedFile() throws IOException {
        Path file = writer.write(TestDataGenerator.generateBatch(5));
        Path quarantine = Files.createDirectories(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY));
        Files.writeString(quarantine.resolve(file.getFileName()), "earlier batch\n");

        assertThrows(IOException.class, () -> writer.quarantine(file, false));

        assertTrue(Files.exists(file), "the batch stays in the buffer");
        assertEquals("earlier batch\n", Files.readString(quarantine.resolve(file.getFileName())));
    }

    /**
     * A released file's move let the cursor past its events, so its TTL deletion is a loss — told by
     * the name, since the session that released it is usually gone by then (ADR-0008).
     */
    @Test
    void cleanup_deletesExpiredQuarantineAndCountsReleasedEventsOnly() throws IOException {
        Path quarantine = Files.createDirectories(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY));
        long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(3);
        Path released = Files.writeString(quarantine.resolve("spill-" + old + "-1-released.jsonl"),
                "{}\n{}\n\n{}\n");
        Path foreign = Files.writeString(quarantine.resolve("spill-" + old + "-2.jsonl"), "{}\n{}\n");
        Path fresh = Files.writeString(
                quarantine.resolve("spill-" + System.currentTimeMillis() + "-3-released.jsonl"), "{}\n");

        DiskSpillWriter.CleanupResult result = writer.cleanup(1, true);

        assertEquals(3, result.releasedEventsLost(), "three events of the released file, none of the other");
        assertEquals(2, result.deletedByTtl(), "a quarantine expiry is a TTL deletion");
        assertFalse(Files.exists(released));
        assertFalse(Files.exists(foreign));
        assertTrue(Files.exists(fresh));
    }

    /**
     * The operator moves a released file back into the buffer with its mark (docs/RUNBOOKS.md). If the
     * buffer then evicts it over {@code max-size-mb}, the loss is the same as by TTL in quarantine.
     * Blank lines pad both files past the 1 MB budget without adding events.
     */
    @Test
    void cleanup_evictingReleasedFileFromBufferCountsItsEventsOnly() throws IOException {
        String padding = " ".repeat(2 * 1024 * 1024) + "\n";
        Files.createDirectories(spillDir);
        Files.writeString(spillDir.resolve("spill-1000-1.jsonl"), "{}\n{}\n" + padding);
        Files.writeString(spillDir.resolve("spill-2000-2-released.jsonl"), "{}\n{}\n{}\n" + padding);

        try (var tightWriter = new DiskSpillWriter(spillDir, 1, "test", metrics)) {
            DiskSpillWriter.CleanupResult result = tightWriter.cleanup(0, true, true);

            assertEquals(2, result.deletedByEviction(), "both files are over the budget");
            assertEquals(3, result.releasedEventsLost(), "three events of the released file, none of the other");
        }
    }

    /**
     * A released file that cleanup fails to delete is still there, and so are its events: charging
     * them would count the same loss again on every pass, once per {@code replay-interval-seconds}.
     * The same pass deletes a released file from the other directory, so the result is not empty and a
     * failed deletion that adds its events, with or without the file, shows up.
     *
     * <p>Deletion is denied by a read-only directory, which root ignores, so the test is skipped as
     * root. Without that limit {@link #cleanup_doesNotCountFileItCouldNotDeleteByTtl()} pins the file
     * and the bytes of a failed deletion, but not its events: the entry root cannot delete there is a
     * directory, and a directory holds no events to count.
     */
    @ParameterizedTest(name = "in quarantine: {0}")
    @ValueSource(booleans = {false, true})
    void cleanup_doesNotChargeReleasedFileItCouldNotDelete(boolean inQuarantine) throws IOException {
        Path quarantine = Files.createDirectories(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY));
        Path denied = inQuarantine ? quarantine : spillDir;
        Path other = inQuarantine ? spillDir : quarantine;
        long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(3);
        Path stuck = Files.writeString(denied.resolve("spill-" + old + "-1-released.jsonl"), "{}\n{}\n{}\n");
        Path deleted = Files.writeString(other.resolve("spill-" + old + "-2-released.jsonl"), "{}\n{}\n");
        denyDeletionOrSkip(denied);
        try {
            DiskSpillWriter.CleanupResult result = writer.cleanup(1, false, true);

            assertTrue(Files.exists(stuck), "precondition: cleanup could not delete it");
            assertFalse(Files.exists(deleted), "precondition: the other file is gone");
            assertEquals(1, result.deletedByTtl(), "only the file that is gone counts");
            assertEquals(2, result.releasedEventsLost(), "its two events; the three still on disk are not lost");
        } finally {
            denied.toFile().setWritable(true);
        }
    }

    /**
     * Quarantine is outside the budget (ADR-0008): a quarantined file deleted by TTL gives the budget
     * nothing back, and the buffer keeps its own size. Buffer and quarantine delete through one method,
     * and only its budget flag keeps them apart.
     */
    @Test
    void cleanup_quarantineTtlGivesNoBytesBackToTheBudget() throws IOException {
        writer.write(TestDataGenerator.generateBatch(5));
        long bufferBytes = writer.getPendingBytes();
        Path quarantine = Files.createDirectories(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY));
        long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(3);
        Files.writeString(quarantine.resolve("spill-" + old + "-1.jsonl"), "{}\n{}\n");

        DiskSpillWriter.CleanupResult result = writer.cleanup(1, false, true);

        assertEquals(1, result.deletedByTtl(), "precondition: the quarantined file expired");
        assertEquals(0L, result.freedBytes(), "quarantine frees nothing the budget counts");
        assertEquals(bufferBytes, writer.getPendingBytes(), "the buffer keeps its size");
    }

    /** Makes {@code dir} read-only, or skips the test where that does not stop deletion (root). */
    private static void denyDeletionOrSkip(Path dir) throws IOException {
        dir.toFile().setWritable(false);
        Path probe = dir.resolve("probe");
        try {
            Files.createFile(probe);
        } catch (IOException _) {
            return;
        }
        Files.delete(probe);
        dir.toFile().setWritable(true);
        assumeTrue(false, "Skipped: running as root (file permissions not enforced)");
    }

    @Test
    void quarantine_marksReleasedFileOnceAndKeepsTimestamp() throws IOException {
        Path file = writer.write(TestDataGenerator.generateBatch(5));
        String name = file.getFileName().toString();

        Path quarantined = writer.quarantine(file, true);

        assertEquals(name.replace(".jsonl", "-released.jsonl"), quarantined.getFileName().toString());
        assertTrue(DiskSpillWriter.isReleased(quarantined));
        assertEquals(DiskSpillWriter.extractTimestamp(file), DiskSpillWriter.extractTimestamp(quarantined));
        // Returned to the buffer by the operator and quarantined again: the mark is not doubled.
        Path returned = Files.move(quarantined, spillDir.resolve(quarantined.getFileName()));
        assertEquals(quarantined.getFileName(), writer.quarantine(returned, true).getFileName());
    }

    @Test
    void cleanup_keepsQuarantineWhenTtlDisabled() throws IOException {
        Path quarantine = Files.createDirectories(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY));
        Path old = Files.writeString(quarantine.resolve("spill-1000-1.jsonl"), "{}\n");

        DiskSpillWriter.CleanupResult result = writer.cleanup(0, true);

        assertTrue(Files.exists(old), "ttl-hours: 0 keeps quarantine forever, as it keeps the buffer");
        assertEquals(0, result.deletedByTtl());
    }

    /**
     * GitLab #92: коллизия имени при публикации spill-файла не должна молча затирать существующий батч.
     * На старом коде с REPLACE_EXISTING (и на POSIX даже без него из-за ATOMIC_MOVE -> rename(2))
     * существующий файл затирался молча; теперь write() бросает FileAlreadyExistsException, старый
     * файл цел, временный файл подчищен, а зарезервированные байты освобождены.
     */
    @Test
    void write_refusesToOverwriteExistingSpillFileOnNameCollision() throws IOException {
        long fixedMillis = 1_700_000_000_000L;
        Path collisionDir = spillDir.resolve("collision");
        Files.createDirectories(collisionDir);

        try (var clockedWriter = new DiskSpillWriter(collisionDir, 10, "test", metrics, null,
                null, null, () -> fixedMillis)) {
            // Создаём файл после конструктора, чтобы sequence остался 0 и следующая запись получила то же имя.
            Path existing = Files.writeString(
                    collisionDir.resolve("spill-" + fixedMillis + "-1.jsonl"), "earlier batch\n");
            List<EventLogItem> items = TestDataGenerator.generateBatch(3);

            assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> clockedWriter.write(items));

            assertEquals("earlier batch\n", Files.readString(existing),
                    "существующий непроигранный батч не должен быть затёрт");
            assertFalse(Files.exists(collisionDir.resolve("spill-" + fixedMillis + "-1.jsonl.tmp")),
                    "временный файл обязан быть удалён при отказе публикации");
            assertEquals(0L, clockedWriter.getPendingBytes(),
                    "счётчик байт буфера не должен вырасти при несостоявшейся публикации");

            // Следующая запись (seq=2) проходит, подтверждая освобождение резерва.
            Path second = clockedWriter.write(items);
            assertNotNull(second);
            assertTrue(Files.exists(second));
        }
    }
}
