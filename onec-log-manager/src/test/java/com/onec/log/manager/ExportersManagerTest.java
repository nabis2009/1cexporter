package com.onec.log.manager;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.core.StorageType;
import com.onec.log.core.WorkAdmission;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import java.util.Set;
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


    /**
     * Провал {@code checkSettings()} не должен оставлять менеджер в состоянии «running».
     *
     * <p>Раньше флаг выставлялся CAS'ом до валидации и при отказе не сбрасывался: повторный
     * {@code start()} — а менеджер это {@code SmartLifecycle}, контейнер зовёт его сам — уходил
     * в no-op по CAS, и менеджер навсегда оставался «запущенным», ничего не запустив.
     */
    @Test
    void testStartWithInvalidSettings_LeavesManagerStoppable() {
        configuration.setEnabled(true);
        configuration.setWritingMaxDop(0); // валится в checkSettings()

        try (ExportersManager manager = new ExportersManager(configuration, _ -> new CountingWriter())) {
            assertThrows(ConfigurationException.class, manager::start);
            assertFalse(manager.isRunning(),
                    "после отказа валидации менеджер не должен считаться запущенным");

            // Прямое следствие: исправив настройку, стартовать можно — CAS больше не заблокирован
            configuration.setWritingMaxDop(1);
            assertDoesNotThrow(manager::start);
            assertTrue(manager.isRunning());
        }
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

    // --- Маршрутизация «папка → storageIds» и остановка экспортёров ---------------------------
    // Привязка живёт в WatcherBinding, а не в общей карте по папке, поэтому совпадающие префиксы
    // путей больше не могут «перетянуть» инфобазу в чужое хранилище, а критерий остановки —
    // пара (path, storageId), а не один путь.

    /** Создаёт папку кластера с одной инфобазой и готовым журналом. */
    private Path createCluster(String dirName, String uuid, String ibName) throws IOException {
        Path folder = tempDir.resolve(dirName);
        Files.createDirectories(folder);
        Files.writeString(folder.resolve("1CV8Clst.lst"),
                "{0,0,{1,{\"" + uuid + "\",0,0,0,0,\"" + ibName + "\"}}}");
        createInfoBaseLog(folder, uuid);
        return folder;
    }

    /** Докладывает на диск журнал инфобазы: без 1Cv8.lgf startExporter отказывается стартовать. */
    private Path createInfoBaseLog(Path clusterFolder, String uuid) throws IOException {
        Path logFolder = clusterFolder.resolve(uuid).resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));
        return clusterFolder.resolve(uuid);
    }

    private static ClstFolder clstFolderOf(Path folder) {
        ClstFolder f = new ClstFolder();
        f.setFolder(folder.toString());
        f.setTemplates(Collections.singletonList(new TemplateItem(".*", "[IBNAME]")));
        return f;
    }

    /** Конфигурация без стартовых папок: все папки добавляются тестом через addClstFolder. */
    private void configureForRouting() {
        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.emptyList());
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");
    }

    private static String key(String path, String storageId) {
        return path + "|" + storageId;
    }

    /**
     * Привязка по тегу с внятной диагностикой: без ассерта регрессия регистрации тега всплыла бы
     * как NPE внутри прод-кода, а не как падение теста с объяснением.
     */
    private static WatcherBinding bindingOf(ExportersManager manager, String tag) {
        WatcherBinding binding = manager.taggedBindingForTest(tag);
        assertNotNull(binding, "привязка для тега '" + tag + "' не зарегистрирована");
        return binding;
    }

    @Test
    void routing_siblingFolderWithSharedPrefix_usesItsOwnStorage() throws IOException {
        configureForRouting();
        // "cluster-bak" начинается с "cluster" как строка — раньше это уводило инфобазу в чужой storage.
        Path base = createCluster("cluster", "uuid1", "DB1");
        Path bak = createCluster("cluster-bak", "uuid2", "DB2");

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(base), List.of("S1"), "tag-base");
            manager.addClstFolder(clstFolderOf(bak), List.of("S2"), "tag-bak");

            assertEquals(
                    Set.of(key(base.resolve("uuid1").toString(), "S1"),
                            key(bak.resolve("uuid2").toString(), "S2")),
                    manager.getActiveExporters(),
                    "инфобаза из cluster-bak должна писать в S2, а не в S1 своего строкового префикса");
        }
    }

    @Test
    void routing_nestedFolder_usesItsOwnStorage() throws IOException {
        configureForRouting();
        Path outer = createCluster("cluster", "uuid1", "DB1");
        Path inner = createCluster("cluster/sub", "uuid2", "DB2");

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(outer), List.of("S1"), "tag-outer");
            manager.addClstFolder(clstFolderOf(inner), List.of("S2"), "tag-inner");

            assertEquals(
                    Set.of(key(outer.resolve("uuid1").toString(), "S1"),
                            key(inner.resolve("uuid2").toString(), "S2")),
                    manager.getActiveExporters(),
                    "вложенная папка должна использовать свои storageIds, а не набор родительской");
        }
    }

    @Test
    void routing_reAddAfterRemove_dropsStaleStorageIds() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            manager.removeClstFolder("tag1");
            manager.addClstFolder(clstFolderOf(folder), List.of("S2"), "tag2");

            assertEquals(Set.of(key(infoBase, "S2")), manager.getActiveExporters(),
                    "после remove привязка к S1 не должна пережить свой watcher");
        }
    }

    @Test
    void removeClstFolder_sameFolderDistinctStorages_stopsOnlyItsOwnExporter() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            manager.addClstFolder(clstFolderOf(folder), List.of("S2"), "tag2");
            assertEquals(Set.of(key(infoBase, "S1"), key(infoBase, "S2")), manager.getActiveExporters(),
                    "разные storageId на одном пути дают два независимых экспортёра");

            manager.removeClstFolder("tag1");

            // Ассерт обеих сторон: S2 жив И S1 остановлен. Проверка только «S2 жив» прошла бы и
            // у реализации, которая не останавливает вообще ничего.
            assertEquals(Set.of(key(infoBase, "S2")), manager.getActiveExporters(),
                    "удаление tag1 обязано остановить (path,S1) и не трогать (path,S2)");
        }
    }

    @Test
    void removeClstFolder_sameFolderSharedStorage_keepsExporterForRemainingTag() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            // acquireBinding ключуется как storageId:dataBaseName, поэтому второй watcher дубль
            // не поднимает — экспортёр физически один и делится между двумя привязками.
            assertEquals(0, manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag2"),
                    "совпадающий storageId для той же БД не должен поднимать второй экспортёр");
            assertEquals(Set.of(key(infoBase, "S1")), manager.getActiveExporters());

            manager.removeClstFolder("tag1");

            assertEquals(Set.of(key(infoBase, "S1")), manager.getActiveExporters(),
                    "общий экспортёр нельзя гасить, пока его обслуживает оставшийся tag2");
        }
    }

    @Test
    void infoBaseDeleted_sameFolderDistinctStorages_keepsOtherTagExporter() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            manager.addClstFolder(clstFolderOf(folder), List.of("S2"), "tag2");

            manager.onInfoBaseDeleted(infoBase, "DB1", bindingOf(manager, "tag1"));

            assertEquals(Set.of(key(infoBase, "S2")), manager.getActiveExporters(),
                    "исчезновение инфобазы у tag1 не должно гасить экспортёр tag2");
        }
    }

    @Test
    void infoBaseDeleted_sameFolderSharedStorage_keepsExporterForRemainingTag() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag2");

            manager.onInfoBaseDeleted(infoBase, "DB1", bindingOf(manager, "tag1"));

            // Ключ (path,S1) «свой» для обеих привязок — критерия «останавливать свои ключи»
            // здесь недостаточно, нужен «не покрыто остальными».
            assertEquals(Set.of(key(infoBase, "S1")), manager.getActiveExporters(),
                    "общий экспортёр нельзя гасить, пока tag2 всё ещё обслуживает эту инфобазу");
        }
    }

    @Test
    void suppressedKey_isNotStartedByWatcherWiring() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.suppressExporter(key(infoBase, "S1"));

            manager.addClstFolder(clstFolderOf(folder), List.of("S1", "S2"), "tag1");

            // Обе стороны: подавленный ключ не поднялся И соседний storageId того же пути поднялся.
            // Проверка только первой прошла бы и у реализации, сломавшей старт целиком.
            assertEquals(Set.of(key(infoBase, "S2")), manager.getActiveExporters(),
                    "подавление одного ключа не должно гасить второй storageId той же инфобазы");
        }
    }

    @Test
    void suppressedPath_blocksEveryStorageIdOfThatPath() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            // Голый путь — вторая форма ключа, которую принимает stopExporterByKey. Матчинг только
            // по композитной форме оставил бы оба экспортёра неподавленными.
            manager.suppressExporter(infoBase);

            manager.addClstFolder(clstFolderOf(folder), List.of("S1", "S2"), "tag1");

            assertEquals(Set.of(), manager.getActiveExporters(),
                    "подавление пути обязано накрывать все его storageId");
        }
    }

    @Test
    void resumeExporter_byPath_liftsCompositeSuppressionsToo() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.suppressExporter(key(infoBase, "S1"));
            manager.suppressExporter(key(infoBase, "S2"));
            manager.addClstFolder(clstFolderOf(folder), List.of("S1", "S2"), "tag1");
            assertEquals(Set.of(), manager.getActiveExporters(), "предусловие: оба ключа подавлены");

            manager.resumeExporter(infoBase);

            assertEquals(Set.of(), manager.getSuppressedKeys(),
                    "снятие подавления с пути должно убирать и его композитные ключи");
            assertEquals(2, manager.reviveExporters(), "после снятия оба ключа должны подниматься");
        }
    }

    @Test
    void startExporterByKey_startsOnlyItsOwnKeyAndLeavesNeighboursUntouched() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        createInfoBaseLog(folder, "uuid2");
        Files.writeString(folder.resolve("1CV8Clst.lst"),
                "{0,0,{2,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"}}}");
        String stopped = folder.resolve("uuid1").toString();
        String neighbour = folder.resolve("uuid2").toString();

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.setMetrics(new ManagerMetrics(registry, manager::getActiveExportersCount));
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            assertEquals(Set.of(key(stopped, "S1"), key(neighbour, "S1")), manager.getActiveExporters(),
                    "предусловие: подняты обе инфобазы папки");

            manager.suppressExporter(key(stopped, "S1"));
            manager.stopExporterByKey(key(stopped, "S1"));
            double stopsAfterStop = counter(registry, "onec.log.manager.exporters.stopped");
            double startsAfterStop = counter(registry, "onec.log.manager.exporters.started");

            int started = manager.startExporterByKey(key(stopped, "S1"));

            assertEquals(1, started, "поднять надо ровно один экспортёр");
            assertEquals(Set.of(key(stopped, "S1"), key(neighbour, "S1")), manager.getActiveExporters());
            // Ключевая проверка — по счётчикам жизненного цикла, а не по конечному состоянию:
            // реализация «снести watcher через addClstFolder и поднять всё заново» дала бы то же
            // множество ключей, но остановила бы и перезапустила соседнюю инфобазу.
            assertEquals(stopsAfterStop, counter(registry, "onec.log.manager.exporters.stopped"),
                    "точечный старт не должен останавливать соседние экспортёры");
            assertEquals(startsAfterStop + 1, counter(registry, "onec.log.manager.exporters.started"),
                    "точечный старт не должен перезапускать соседние экспортёры");
        }
    }

    @Test
    void reviveExporters_skipsSuppressedKeyAndRevivesItsNeighbour() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        createInfoBaseLog(folder, "uuid2");
        Files.writeString(folder.resolve("1CV8Clst.lst"),
                "{0,0,{2,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"}}}");
        String suppressed = folder.resolve("uuid1").toString();
        String neighbour = folder.resolve("uuid2").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");

            manager.suppressExporter(key(suppressed, "S1"));
            manager.stopExporterByKey(key(suppressed, "S1"));
            manager.stopExporterByKey(key(neighbour, "S1"));

            // Ровно то, что делает ExporterRevivalScheduler раз в минуту.
            int revived = manager.reviveExporters();

            // Обе стороны: подавленный ключ не вернулся И соседний вернулся. Без второй половины
            // тест прошёл бы и у реализации, сломавшей ревайвал целиком.
            assertEquals(1, revived, "ревайвал обязан поднять только неподавленный ключ");
            assertEquals(Set.of(key(neighbour, "S1")), manager.getActiveExporters());
        }
    }

    @Test
    void startExporterByKey_ignoresKeyServedByAnotherStorage() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");

            assertEquals(0, manager.startExporterByKey(key(infoBase, "S2")),
                    "ключ с чужим storageId не обслуживается этой привязкой");
            assertEquals(Set.of(key(infoBase, "S1")), manager.getActiveExporters());
        }
    }

    private static double counter(SimpleMeterRegistry registry, String name) {
        return registry.get(name).counter().count();
    }

    @Test
    void infoBaseAdded_usesStorageIdsOfItsOwnWatcher() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        Path newInfoBase = createInfoBaseLog(folder, "uuid9");

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");

            manager.onInfoBaseAdded(newInfoBase.toString(), "DB9", "DB9",
                    bindingOf(manager, "tag1"));

            assertTrue(manager.getActiveExporters().contains(key(newInfoBase.toString(), "S1")),
                    "инфобаза, появившаяся после старта, должна получить storageIds своего watcher'а");
        }
    }

    @Test
    void removeClstFolder_lateInfoBaseAddedEvent_doesNotStartOrphanExporter() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        Path newInfoBase = createInfoBaseLog(folder, "uuid9");

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            WatcherBinding stale = bindingOf(manager, "tag1");

            manager.removeClstFolder("tag1");

            // Событие от watcher'а, чей поток пережил таймаут join в close(): привязки уже нет,
            // свип по её ключам прошёл — поднятый экспортёр остался бы навсегда.
            manager.onInfoBaseAdded(newInfoBase.toString(), "DB9", "DB9", stale);

            assertFalse(manager.getActiveExporters().contains(key(newInfoBase.toString(), "S1")),
                    "протухшее событие состава не должно поднимать экспортёр снятой привязки");
        }
    }

    @Test
    void infoBaseDeleted_staleBinding_keepsDirectExporter() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            WatcherBinding stale = bindingOf(manager, "tag1");

            manager.removeClstFolder("tag1");
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"),
                    "после снятия привязки пара (path, S1) свободна");

            // Привязки в clstWatchers уже нет, поэтому «покрыто остальными» её ключ не защищает:
            // без проверки протухания критерий снёс бы чужой, прямой экспортёр.
            manager.onInfoBaseDeleted(infoBase, "DB1", stale);

            assertEquals(Set.of(key(infoBase, "S1")), manager.getActiveExporters(),
                    "протухшее событие состава не должно гасить экспортёр, заведённый напрямую");
        }
    }

    @Test
    void addClstFolder_duplicateStorageIds_deduplicated() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            int started = manager.addClstFolder(clstFolderOf(folder), List.of("S1", "S1"), "tag1");

            assertEquals(1, started, "дубликат storageId не должен давать второй экспортёр");
            // Одного счётчика мало: он вернёт 1 и без дедупликации — второй проход отсекается
            // конфликтом в acquireBinding. Дубликат виден только в самой привязке.
            assertEquals(List.of("S1"), bindingOf(manager, "tag1").storageIds(),
                    "WatcherBinding должен схлопывать дубликаты storageIds");
        }
    }
}
