package com.onec.log.manager;

import com.onec.log.core.StorageType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;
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

            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() >= 4),
                    "Expected 4 registered exporters");

            // Running count should never exceed maxConcurrentExporters
            assertTrue(awaitCondition(() -> manager.getRunningExportersCount() > 0),
                    "Expected some running exporters");
            assertTrue(manager.getRunningExportersCount() <= 2,
                    "Running count should not exceed maxConcurrentExporters (2), got: " + manager.getRunningExportersCount());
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

            // Reduce concurrent limit from 4 to 2
            configuration.setMaxConcurrentExporters(2);
            manager.applyConfigurationChanges();

            // Eventually only 2 should be running
            assertTrue(awaitCondition(() -> manager.getRunningExportersCount() <= 2),
                    "Expected running count to decrease to 2 or less after reducing limit");
            assertTrue(manager.getRunningExportersCount() > 0,
                    "Expected at least 1 running exporter");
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
}
