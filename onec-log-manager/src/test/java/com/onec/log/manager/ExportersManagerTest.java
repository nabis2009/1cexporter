package com.onec.log.manager;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.StorageType;
import com.onec.log.core.WorkAdmission;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

class ExportersManagerTest {

    @TempDir
    Path tempDir;

    private Configuration configuration;

    @BeforeEach
    void setUp() {
        configuration = new Configuration();
    }

    @Test
    void testStart_SucceedsWithEmptyFolders() {
        // Default is empty list — should start successfully and await folder additions
        try (ExportersManager manager1 = new ExportersManager(configuration)) {
            manager1.start();
            assertTrue(manager1.isRunning());
            assertEquals(0, manager1.getActiveExportersCount());
        }

        configuration.setClstFolders(Collections.emptyList());
        try (ExportersManager manager2 = new ExportersManager(configuration)) {
            manager2.start();
            assertTrue(manager2.isRunning());
            assertEquals(0, manager2.getActiveExportersCount());
        }
    }

    @Test
    void testCheckSettings_DoesNotThrow_WhenFolderDoesNotExist() {
        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.resolve("non_existent").toString());
        configuration.setClstFolders(Collections.singletonList(folder));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            assertDoesNotThrow(manager::start);
        }
    }

    @Test
    void testStart_StartsExportersForExistingLogFiles() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
        Path logFolder = tempDir.resolve("uuid1").resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));

        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.singletonList(folder));
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() >= 1),
                    "Expected at least 1 active exporter");
        }
    }

    @Test
    void testStart_StartsExportersWithElasticSearch() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
        Path logFolder = tempDir.resolve("uuid1").resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));

        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.singletonList(folder));
        configuration.setStorageType(StorageType.ELASTICSEARCH);

        com.onec.log.exporter.elasticsearch.ElasticSearchNode node = new com.onec.log.exporter.elasticsearch.ElasticSearchNode();
        node.setHost("http://localhost:9200");
        node.setAuthenticationType(com.onec.log.exporter.auth.AuthenticationType.NONE);
        configuration.setElasticSearchNodes(Collections.singletonList(node));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() >= 1),
                    "Expected at least 1 active exporter");
        }
    }

    @Test
    void testStart_UnsupportedStorageExporterStops() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
        Path logFolder = tempDir.resolve("uuid1").resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));

        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.singletonList(folder));
        configuration.setStorageType(StorageType.NONE);

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() == 0),
                    "Expected exporter to stop due to unsupported storage");
        }
    }

    @Test
    void testStart_PopulatesExporterDatabaseNames() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
        Path logFolder = tempDir.resolve("uuid1").resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));

        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.singletonList(folder));
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() >= 1),
                    "Expected at least 1 active exporter");

            Map<String, String> dbNames = manager.getExporterDatabaseNames();
            assertFalse(dbNames.isEmpty(), "exporterDatabaseNames should be populated");
            assertTrue(dbNames.containsValue("DB1"), "Should contain database name 'DB1'");
        }
    }

    @Test
    void testStart_SkipsNewFormatLogs() throws IOException {
         Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
         Files.createDirectories(tempDir.resolve("uuid1").resolve("1Cv8Log"));

         ClstFolder folder = new ClstFolder();
         folder.setFolder(tempDir.toString());
         folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));

         configuration.setClstFolders(Collections.singletonList(folder));

         try (ExportersManager manager = new ExportersManager(configuration)) {
             manager.start();

             assertEquals(0, manager.getActiveExportersCount());
         }
    }

    @Test
    void testStart_ExportersPauseWhenDisabled() throws IOException {
        configuration.setEnabled(false);
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");

        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
        Path logFolder = tempDir.resolve("uuid1").resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));
        configuration.setClstFolders(Collections.singletonList(folder));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            assertTrue(manager.isRunning());

            // Exporters registered but paused — they exist in runExporters but don't create sessions
            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() >= 1),
                    "Expected at least 1 registered exporter");

            // Enable and signal
            configuration.setEnabled(true);
            manager.applyConfigurationChanges();

            // Exporter should still be active (now running)
            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() >= 1),
                    "Expected exporter to remain active after enabling");
        }
    }

    @Test
    void testApplyConfigurationChanges_DisableStopsSessions() throws IOException {
        configuration.setEnabled(true);
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");

        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
        Path logFolder = tempDir.resolve("uuid1").resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));
        configuration.setClstFolders(Collections.singletonList(folder));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() >= 1),
                    "Expected at least 1 active exporter");

            // Disable
            configuration.setEnabled(false);
            manager.applyConfigurationChanges();

            // Exporter should remain registered but paused
            assertTrue(manager.isRunning());
            assertTrue(manager.getActiveExportersCount() >= 1,
                    "Exporter should still be registered even when disabled");
        }
    }

    @Test
    void testSignalEnabledChanged_DoesNotThrowWhenNoWaiters() {
        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            assertDoesNotThrow(manager::signalEnabledChanged);
        }
    }

    @Test
    void testApplyConfigurationChanges_UpdatesSemaphorePermits() {
        configuration.setMaxConcurrentExporters(5);

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            configuration.setMaxConcurrentExporters(15);
            manager.applyConfigurationChanges();

            // No assertion on internal semaphore state directly, but no exception should be thrown
            assertTrue(manager.isRunning());
        }
    }

    @Test
    void testApplyConfigurationChanges_DoesNothingWhenNotRunning() {
        try (ExportersManager manager = new ExportersManager(configuration)) {
            // Not started — should not throw
            assertDoesNotThrow(manager::applyConfigurationChanges);
        }
    }

    @Test
    void testGetRunningExportersCount_ReturnsZeroWhenIdle() {
        configuration.setMaxConcurrentExporters(10);
        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            assertEquals(0, manager.getRunningExportersCount());
        }
    }

    @Test
    void testGetRunningExportersCount_NeverExceedsMax() throws IOException {
        configuration.setMaxConcurrentExporters(2);
        configuration.setEnabled(true);
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");

        // Create 4 info bases
        StringBuilder clstContent = new StringBuilder("{0,0,{4");
        for (int i = 1; i <= 4; i++) {
            clstContent.append(",{\"uuid").append(i).append("\",0,0,0,0,\"DB").append(i).append("\"}");
            Path logFolder = tempDir.resolve("uuid" + i).resolve("1Cv8Log");
            Files.createDirectories(logFolder);
            Files.createFile(logFolder.resolve("1Cv8.lgf"));
        }
        clstContent.append("}}");
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), clstContent.toString());

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));
        configuration.setClstFolders(Collections.singletonList(folder));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            // W-12: a work-admission slot bounds concurrently-DRAINING paths, not started sessions.
            // With max-concurrent-exporters=2 and 4 infobases, ALL 4 must start (no upfront-permit
            // starvation, which previously left 2 of them parked forever).
            assertTrue(awaitCondition(() -> manager.getRunningExportersCount() >= 4),
                    "all 4 infobases must start despite max-concurrent-exporters=2, got: "
                            + manager.getRunningExportersCount());
        }
    }

    @Test
    void testApplyConfigurationChanges_ReducesConcurrentLimit() throws IOException {
        configuration.setMaxConcurrentExporters(4);
        configuration.setEnabled(true);
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");

        // Create 4 info bases
        StringBuilder clstContent = new StringBuilder("{0,0,{4");
        for (int i = 1; i <= 4; i++) {
            clstContent.append(",{\"uuid").append(i).append("\",0,0,0,0,\"DB").append(i).append("\"}");
            Path logFolder = tempDir.resolve("uuid" + i).resolve("1Cv8Log");
            Files.createDirectories(logFolder);
            Files.createFile(logFolder.resolve("1Cv8.lgf"));
        }
        clstContent.append("}}");
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), clstContent.toString());

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));
        configuration.setClstFolders(Collections.singletonList(folder));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            assertTrue(awaitCondition(() -> manager.getRunningExportersCount() >= 4),
                    "Expected 4 running exporters before reduction");
            assertEquals(4, manager.getMaxConcurrentExporters());

            // Reduce the concurrent limit from 4 to 2. The throttle now bounds concurrently-draining
            // paths (the semaphore), not started sessions — so the running count stays at 4 while the
            // effective admission limit drops to 2.
            configuration.setMaxConcurrentExporters(2);
            manager.applyConfigurationChanges();

            assertEquals(2, manager.getMaxConcurrentExporters(),
                    "reduced limit must propagate to the admission semaphore");
            assertTrue(manager.getRunningExportersCount() >= 4,
                    "all sessions keep running; only the number allowed to drain at once shrinks");
        }
    }

    @Test
    void testGetMaxConcurrentExporters_ReturnsConfiguredValue() {
        configuration.setMaxConcurrentExporters(15);
        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            assertEquals(15, manager.getMaxConcurrentExporters());
        }
    }

    @Test
    void testDynamicSemaphore_IncreasePermits() {
        var semaphore = new ExportersManager.DynamicSemaphore(5);
        assertEquals(5, semaphore.getMaxPermits());
        assertEquals(5, semaphore.availablePermits());

        semaphore.setMaxPermits(10);
        assertEquals(10, semaphore.getMaxPermits());
        assertEquals(10, semaphore.availablePermits());
    }

    @Test
    void testDynamicSemaphore_DecreasePermits() {
        var semaphore = new ExportersManager.DynamicSemaphore(10);
        assertEquals(10, semaphore.getMaxPermits());

        semaphore.setMaxPermits(3);
        assertEquals(3, semaphore.getMaxPermits());
        // Available permits reduced by 7 (may go negative if acquired)
        assertEquals(3, semaphore.availablePermits());
    }

    @Test
    void testDynamicSemaphore_SamePermits() {
        var semaphore = new ExportersManager.DynamicSemaphore(5);
        semaphore.setMaxPermits(5);
        assertEquals(5, semaphore.getMaxPermits());
        assertEquals(5, semaphore.availablePermits());
    }

    // === Владение writer'ом: закрытие ровно один раз в окне до создания экспортёра ===

    /**
     * Отказ конструктора {@code EventLogExporter} — единственное окно, где writer'ом ещё
     * никто не владеет и закрыть его больше некому.
     *
     * <p>{@code portion = 0} валится в {@code validateSettings()} внутри конструктора:
     * {@code checkSettings()} менеджера проверяет только {@code writingMaxDop} и
     * {@code collectedFactor}, поэтому отказ доживает ровно до нужной точки.
     *
     * <p>Считать закрытия на одном экземпляре нельзя: отказ уходит в общий catch
     * {@code runSessionWithErrorHandling}, который не выставляет shutdownToken, поэтому
     * цикл ретрая повторяется и запрашивает у фабрики новый writer на каждой итерации.
     * Утверждение — «каждый выданный экземпляр закрыт ровно один раз».
     */
    @Test
    void testExporterConstructorFailure_ClosesEveryIssuedWriterExactlyOnce() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
        Path logFolder = tempDir.resolve("uuid1").resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));

        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.singletonList(folder));
        // storageType намеренно не выставляется: фабрика подменена ниже, а
        // Configuration.storageType читает только DefaultStorageFactory.
        configuration.setPortion(0);

        var issued = new java.util.concurrent.CopyOnWriteArrayList<CountingWriter>();
        StorageFactory factory = _ -> {
            var writer = new CountingWriter();
            issued.add(writer);
            return writer;
        };

        try (ExportersManager manager = new ExportersManager(configuration, factory)) {
            manager.start();
            // Ждём именно закрытия, а не выдачи: между созданием writer'а и его закрытием
            // в createExporter есть промежуток, и проверка сразу после выдачи гонялась бы.
            assertTrue(awaitCondition(() -> !issued.isEmpty() && issued.get(0).closeCount.get() > 0),
                    "Expected the first issued writer to be closed by the failing session");
        }

        assertEquals(1, issued.get(0).closeCount.get(),
                "Writer must be closed exactly once (leak guard: never zero)");
        for (CountingWriter writer : issued) {
            assertTrue(writer.closeCount.get() <= 1,
                    "No writer may be closed more than once, got " + writer.closeCount.get());
        }
    }

    /** Writer, который только считает закрытия: запись до неё не доходит. */
    private static final class CountingWriter implements com.onec.log.core.EventLogWriter {
        private final java.util.concurrent.atomic.AtomicInteger closeCount =
                new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public java.util.concurrent.CompletableFuture<Void> writeEventLogDataAsync(
                java.util.List<com.onec.log.model.EventLogItem> entities) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
            closeCount.incrementAndGet();
        }
    }

    // === addClstFolder: типы исключений не должны поехать после рефакторинга ===

    @Test
    void testAddClstFolder_InvalidTemplateMask_ThrowsConfigurationException() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        // Невалидный regex — падает конструктор ClstWatcher, watcher закрывать нечего
        folder.setTemplates(Collections.singletonList(new TemplateItem("[", "[IBNAME]")));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            assertThrows(com.onec.log.core.exception.ConfigurationException.class,
                    () -> manager.addClstFolder(folder));
        }
    }

    @Test
    void testAddClstFolder_MissingClstFile_WrappedInConfigurationException() {
        // Каталог существует, но 1CV8Clst.lst нет: LogFileNotFoundException из ClstWatcher
        // должен приехать наружу завёрнутым в ConfigurationException.
        ClstFolder folder = new ClstFolder();
        folder.setFolder(tempDir.toString());
        folder.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            assertThrows(com.onec.log.core.exception.ConfigurationException.class,
                    () -> manager.addClstFolder(folder));
        }
    }

    private static boolean awaitCondition(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        return condition.getAsBoolean();
    }

    @Test
    void handleReferenceTimeout_marksPoisonAfterMaxRestartsAtSamePosition() {
        try (ExportersManager manager = new ExportersManager(configuration)) {
            String key = "path|storage";
            assertFalse(manager.isPoison(key, "f.lgp", 100L));

            manager.handleReferenceTimeout(key, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException("boom")));
            manager.handleReferenceTimeout(key, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException("boom")));
            assertFalse(manager.isPoison(key, "f.lgp", 100L), "not poison before the restart limit");

            manager.handleReferenceTimeout(key, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException("boom")));
            assertTrue(manager.isPoison(key, "f.lgp", 100L), "poison after MAX_POISON_RESTARTS at the same position");
        }
    }

    @Test
    void handleReferenceTimeout_resetsStreakWhenPositionChanges() {
        try (ExportersManager manager = new ExportersManager(configuration)) {
            String key = "path|storage";
            // two timeouts at position 100, then the streak moves to position 200
            manager.handleReferenceTimeout(key, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException()));
            manager.handleReferenceTimeout(key, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException()));
            manager.handleReferenceTimeout(key, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 200L, new RuntimeException()));
            manager.handleReferenceTimeout(key, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 200L, new RuntimeException()));

            assertFalse(manager.isPoison(key, "f.lgp", 100L), "streak at 100 was reset, must not be poison");
            assertFalse(manager.isPoison(key, "f.lgp", 200L), "only two consecutive at 200 so far");

            manager.handleReferenceTimeout(key, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 200L, new RuntimeException()));
            assertTrue(manager.isPoison(key, "f.lgp", 200L), "third consecutive at 200 -> poison");
            assertFalse(manager.isPoison(key, "f.lgp", 100L));
        }
    }

    @Test
    void workAdmission_coLocatedHoldersOnSamePathShareOneSlot() throws Exception {
        configuration.setMaxConcurrentExporters(2);
        try (ExportersManager manager = new ExportersManager(configuration)) {
            WorkAdmission a1 = manager.newWorkAdmissionForTest("/ib1");
            WorkAdmission a2 = manager.newWorkAdmissionForTest("/ib1"); // same path (co-located)
            WorkAdmission b = manager.newWorkAdmissionForTest("/ib2");

            assertTrue(a1.acquire(CancellationToken.NONE));
            assertTrue(a2.acquire(CancellationToken.NONE));
            assertEquals(1, manager.availableAdmissionSlotsForTest(),
                    "two co-located holders share a single path slot");

            assertTrue(b.acquire(CancellationToken.NONE));
            assertEquals(0, manager.availableAdmissionSlotsForTest());

            a1.release();
            assertEquals(0, manager.availableAdmissionSlotsForTest(),
                    "path slot stays held while the other co-located holder is still busy");
            a2.release();
            assertEquals(1, manager.availableAdmissionSlotsForTest(),
                    "path slot released when the last co-located holder goes idle");
            b.release();
            assertEquals(2, manager.availableAdmissionSlotsForTest());
        }
    }

    @Test
    void workAdmission_concurrentCoLocatedCycling_neverOverOrUnderReleases() throws Exception {
        configuration.setMaxConcurrentExporters(2);
        try (ExportersManager manager = new ExportersManager(configuration)) {
            int paths = 4;
            int holdersPerPath = 3;
            int iterations = 300;

            List<WorkAdmission> admissions = new ArrayList<>();
            for (int p = 0; p < paths; p++) {
                for (int h = 0; h < holdersPerPath; h++) {
                    admissions.add(manager.newWorkAdmissionForTest("/p" + p));
                }
            }

            // Sampler runs alongside the cycling and records the max number of available slots ever
            // observed. Over-release would transiently push it above the limit, which the final
            // ==2 check alone could miss if a later over-acquire rebalanced it.
            AtomicInteger maxAvailableSeen = new AtomicInteger(0);
            AtomicBoolean sampling = new AtomicBoolean(true);

            List<Future<?>> futures = new ArrayList<>();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<?> sampler = pool.submit(() -> {
                    while (sampling.get()) {
                        maxAvailableSeen.accumulateAndGet(manager.availableAdmissionSlotsForTest(), Math::max);
                    }
                    return null;
                });

                for (WorkAdmission a : admissions) {
                    futures.add(pool.submit(() -> {
                        for (int i = 0; i < iterations; i++) {
                            if (a.acquire(CancellationToken.NONE)) {
                                a.release();
                            }
                        }
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    f.get(60, TimeUnit.SECONDS);
                }
                sampling.set(false);
                sampler.get(5, TimeUnit.SECONDS);
            }

            // Assert in the main thread so a violation actually fails the test.
            assertTrue(maxAvailableSeen.get() <= 2,
                    "available admission slots must never exceed the limit at any instant (no transient "
                            + "over-release); observed max " + maxAvailableSeen.get());
            assertEquals(2, manager.availableAdmissionSlotsForTest(),
                    "after balanced concurrent co-located cycling the semaphore must return to full "
                            + "(P3: no over-release; and no leaked slot)");
        }
    }
}
