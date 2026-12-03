package com.onec.log.manager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.core.StorageType;
import com.onec.log.core.WorkAdmission;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.core.exception.ReferenceResolutionException;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import com.onec.log.exporter.EventLogExporterException;
import com.onec.log.exporter.ExportConnectionException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.manager.watch.FakeWatch;
import com.onec.log.manager.watch.FolderWatchHubs;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.NoOpEventLogWriter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

    /**
     * Кольцо причин: {@code Throwable.initCause} запрещает только прямую самоссылку, а кольцо из двух
     * звеньев собирается штатно. Текст причины обязан на нём закончиться и взять последнее звено до
     * повтора. Предел времени — чтобы зависание было падением теста, а не зависшей сборкой.
     */
    @Test
    void describeFailure_endsOnARingOfCauses() {
        IllegalStateException outer = new IllegalStateException("outer");
        IllegalArgumentException inner = new IllegalArgumentException("inner");
        outer.initCause(inner);
        inner.initCause(outer);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                assertEquals("IllegalArgumentException: inner", ExportersManager.describeFailure(outer)));
    }

    /**
     * Таймаут чтения курсора у Elasticsearch и OpenSearch: {@code CompletableFuture.get(timeout)}
     * бросает {@code TimeoutException} без сообщения, и корневая причина — голый тип. Суть — в
     * сообщении обёртки над ним (#110).
     */
    @Test
    void describeFailure_takesTheWrapperMessageWhenTheRootHasNone() {
        Exception timeout = new ExportConnectionException(
                "Timed out after 5s reading event log position", new TimeoutException());

        assertEquals("ExportConnectionException: Timed out after 5s reading event log position",
                ExportersManager.describeFailure(timeout));
    }

    /**
     * Цепочка ClickHouse: суть несёт корень, а обёртки — изменчивые queryId и длительность. Причина
     * обязана остаться корнем, иначе строка повтора из #87 перестала бы срабатывать.
     */
    @Test
    void describeFailure_keepsTheRootWhenItHasAMessage() {
        Exception failure = new EventLogExporterException("Unexpected error during export",
                new IllegalStateException("insert failed, queryId=42, elapsed 1.3 s",
                        new SQLException("Code: 60. DB::Exception: Table default.EventLogItems does not exist")));

        assertEquals("SQLException: Code: 60. DB::Exception: Table default.EventLogItems does not exist",
                ExportersManager.describeFailure(failure));
    }

    /**
     * Обёртка, построенная из одной причины, получает сообщение {@code cause.toString()} — это
     * пересказ причины, а не сообщение: {@code ExecutionException} из {@code get()} так и приходит.
     */
    @Test
    void describeFailure_skipsAMessageThatOnlyRepeatsTheCause() {
        Exception failure = new ExportConnectionException("Failed to read event log position",
                new ExecutionException(new TimeoutException()));

        assertEquals("ExportConnectionException: Failed to read event log position",
                ExportersManager.describeFailure(failure));
    }

    @Test
    void describeFailure_fallsBackToTheRootTypeWhenNoOneHasAMessage() {
        Exception failure = new IllegalStateException(new TimeoutException());

        assertEquals("TimeoutException", ExportersManager.describeFailure(failure));
    }

    @Test
    void handleReferenceTimeout_marksPoisonAfterMaxRestartsAtSamePosition() throws IOException {
        String infoBase = failingExporterInfoBase();
        try (ExportersManager manager = new ExportersManager(configuration, _ -> new NoOpEventLogWriter())) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            String key = key(infoBase, "S1");
            AtomicBoolean loop = Objects.requireNonNull(manager.loopTokenOf(key));
            assertFalse(manager.isPoison(key, "f.lgp", 100L));

            manager.handleReferenceTimeout(key, loop, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException("boom")));
            manager.handleReferenceTimeout(key, loop, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException("boom")));
            assertFalse(manager.isPoison(key, "f.lgp", 100L), "not poison before the restart limit");

            manager.handleReferenceTimeout(key, loop, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException("boom")));
            assertTrue(manager.isPoison(key, "f.lgp", 100L), "poison after MAX_POISON_RESTARTS at the same position");
        }
    }

    @Test
    void handleReferenceTimeout_resetsStreakWhenPositionChanges() throws IOException {
        String infoBase = failingExporterInfoBase();
        try (ExportersManager manager = new ExportersManager(configuration, _ -> new NoOpEventLogWriter())) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            String key = key(infoBase, "S1");
            AtomicBoolean loop = Objects.requireNonNull(manager.loopTokenOf(key));
            // two timeouts at position 100, then the streak moves to position 200
            manager.handleReferenceTimeout(key, loop, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException()));
            manager.handleReferenceTimeout(key, loop, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException()));
            manager.handleReferenceTimeout(key, loop, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 200L, new RuntimeException()));
            manager.handleReferenceTimeout(key, loop, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 200L, new RuntimeException()));

            assertFalse(manager.isPoison(key, "f.lgp", 100L), "streak at 100 was reset, must not be poison");
            assertFalse(manager.isPoison(key, "f.lgp", 200L), "only two consecutive at 200 so far");

            manager.handleReferenceTimeout(key, loop, "db",
                    new ReferenceResolutionTimeoutException("f.lgp", 200L, new RuntimeException()));
            assertTrue(manager.isPoison(key, "f.lgp", 200L), "third consecutive at 200 -> poison");
            assertFalse(manager.isPoison(key, "f.lgp", 100L));
        }
    }

    /**
     * Сбой разрешения ссылок (#147) — отказ сессии, а не таймаут: отказ записан, счётчик ошибок растёт,
     * полная строка отказа — строка сессии, а в серию таймаутов к ядовитой записи сбой не засчитан. Будь
     * он принят за таймаут, отказа на экране не было бы вовсе — таймаут менеджер не считает отказом; будь
     * он засчитан и в серию, два таймаута на той же позиции сделали бы событие ядовитой записью.
     * Исключение здесь бросает чтение курсора: менеджер различает отказы по цепочке причин, а не по месту.
     */
    @Test
    void referenceResolutionFailure_isASessionFailure_notATimeout() throws IOException {
        String infoBase = failingExporterInfoBase();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        var failure = new ReferenceResolutionException("f.lgp", 100L,
                new LogParseException("I/O error while reading LGF file: 1Cv8.lgf"));

        try (CapturedLog log = CapturedLog.of(ExportersManager.class);
             ExportersManager manager = new ExportersManager(configuration, _ -> new CursorReadFailing(failure))) {
            manager.setMetrics(new ManagerMetrics(registry, manager));
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            String key = key(infoBase, "S1");

            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(key)),
                    "сбой разрешения ссылок — отказ экспортёра");
            assertEquals("LogParseException: I/O error while reading LGF file: 1Cv8.lgf",
                    manager.getExporterFailures().get(key).reason());
            assertTrue(errorCount(registry) >= 1, "отказ считается вместе с записью");
            // logFailure() runs after exporterFailures.compute() releases the key; wait for the log event
            // rather than reading CapturedLog immediately after containsKey() becomes true.
            assertTrue(awaitCondition(() -> log.events(Level.ERROR).stream().anyMatch(e ->
                            e.getFormattedMessage().equals("Failed to execute EventLogExporter for database: DB1")
                                    && carries(e.getThrowableProxy(), ReferenceResolutionException.class))),
                    () -> "полная строка отказа сессии со сбоем в стектрейсе: " + messages(log.events(Level.ERROR)));

            AtomicBoolean loop = Objects.requireNonNull(manager.loopTokenOf(key));
            for (int i = 0; i < 2; i++) {
                manager.handleReferenceTimeout(key, loop, "DB1",
                        new ReferenceResolutionTimeoutException("f.lgp", 100L, new RuntimeException()));
            }
            assertFalse(manager.isPoison(key, "f.lgp", 100L),
                    "в серию таймаутов сбой не засчитан: два таймаута после него — ещё не ядовитая запись");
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
            // acquireBinding держит привязку на пару (storageId, dataBaseName), поэтому второй
            // watcher дубль не поднимает — экспортёр физически один и делится между двумя тегами.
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
            manager.setMetrics(new ManagerMetrics(registry, manager));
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

    /**
     * Регрессия #33: привязка к хранилищу — пара, а не склеенная строка.
     *
     * <p>Пары {@code ("S", "a:b")} и {@code ("S:a", "b")} различны, но склейка через {@code ":"}
     * давала для обеих один ключ {@code "S:a:b"}, и второй экспортёр молча не поднимался: оператор
     * видел WARN о конфликте, неотличимый от настоящего. Оба символа легальны — имя ИБ приходит из
     * свободного шаблона {@code [IBNAME]}, идентификатор хранилища принимается от клиента как есть.
     *
     * <p>Композитные ключи здесь заведомо различны ({@code path|S} и {@code path|S:a}), поэтому
     * единственная возможная причина отказа во втором старте — привязка.
     */
    // --- #57: остановка экспортёра снимает спилловые gauge ровно его буфера.

    private static long spillGauges(SimpleMeterRegistry registry, String qualifier) {
        return registry.find("onec.log.spill.pending.files").tag("qualifier", qualifier).gauges().size();
    }

    /**
     * Спилловые gauge регистрирует SpillStorageFactoryDecorator под квалификатором сессии; здесь
     * они регистрируются напрямую под тем же ExporterKey.storageQualifier(), потому что проверяется
     * не декоратор, а то, что менеджер при остановке вычисляет тот же квалификатор и передаёт его.
     * Красный на «unregisterExporter(databaseName)» без квалификатора: снялся бы только «_none».
     */
    @Test
    void stopExporter_removesSpillGaugesOfItsOwnQualifierAndKeepsTheSiblings() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        String qualifierS1 = new ExporterKey(infoBase, "S1").storageQualifier();
        String qualifierS2 = new ExporterKey(infoBase, "S2").storageQualifier();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.setExportMetrics(metrics);
            manager.start();
            manager.addClstFolder(clstFolderOf(folder), List.of("S1"), "tag1");
            manager.addClstFolder(clstFolderOf(folder), List.of("S2"), "tag2");
            String databaseName = manager.getExporterDatabaseNames().get(key(infoBase, "S1"));
            assertNotNull(databaseName, "экспортёр (path,S1) должен быть зарегистрирован");
            metrics.registerSpillGauges("clickhouse", databaseName, qualifierS1, () -> 1, () -> 10);
            metrics.registerSpillGauges("clickhouse", databaseName, qualifierS2, () -> 2, () -> 20);

            manager.removeClstFolder("tag1");

            assertEquals(0, spillGauges(registry, qualifierS1), "gauge остановленного (path,S1) сняты");
            assertEquals(1, spillGauges(registry, qualifierS2), "gauge живого (path,S2) не тронуты");
        }
    }

    /**
     * Второй путь завершения: цикл экспортёра выходит сам (ConfigurationException из фабрики),
     * stopSingleExporter не вызывается вовсе. Красный на текущем коде — releaseOwnership метрики
     * не снимал.
     */
    @Test
    void selfTerminatingExporter_removesItsSpillGaugesViaReleaseOwnership() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        String qualifier = new ExporterKey(infoBase, "S1").storageQualifier();
        StorageFactory failingFactory = dataBaseName -> {
            throw new ConfigurationException("storage S1 is misconfigured");
        };

        try (ExportersManager manager = new ExportersManager(configuration, failingFactory)) {
            manager.setExportMetrics(metrics);
            manager.start();
            metrics.registerSpillGauges("clickhouse", "DB1", qualifier, () -> 1, () -> 10);

            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            assertTrue(awaitCondition(() -> manager.getActiveExporters().isEmpty()),
                    "экспортёр обязан завершиться сам после ConfigurationException");
            assertTrue(awaitCondition(() -> spillGauges(registry, qualifier) == 0),
                    "самозавершение обязано снять спилловые gauge через releaseOwnership");
        }
    }

    @Test
    void directExporters_colonInStorageIdAndDatabase_doNotCollide() throws IOException {
        configureForRouting();
        Path folder = createCluster("cluster", "uuid1", "DB1");
        String infoBase = folder.resolve("uuid1").toString();

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();

            assertTrue(manager.addDirectExporter(infoBase, "a:b", "S"));
            assertTrue(manager.addDirectExporter(infoBase, "b", "S:a"),
                    "разные пары (storageId, БД) не должны конфликтовать из-за склейки через ':'");

            assertEquals(Set.of(key(infoBase, "S"), key(infoBase, "S:a")),
                    manager.getActiveExporters(),
                    "оба экспортёра обязаны быть подняты");
        }
    }

    // --- #83: отказ экспортёра — факт, принадлежащий менеджеру.

    /** Фабрика, отказывающая на конструкторе хранилища: цикл экспортёра при этом не выходит. */
    private static StorageFactory storageConstructorFailing(String message) {
        return _ -> {
            throw new IllegalArgumentException(message);
        };
    }

    /** Фабрика, отказывающая на разрешении конфигурации: цикл экспортёра выходит. */
    private static StorageFactory configurationFailing(String message) {
        return _ -> {
            throw new ConfigurationException(message);
        };
    }

    /** Кластер с одной инфобазой; возвращает путь к ней — единственное, что нужно этим тестам. */
    private String failingExporterInfoBase() throws IOException {
        configureForRouting();
        return createCluster("cluster", "uuid1", "DB1").resolve("uuid1").toString();
    }

    /**
     * Инвариант спеки: причина видна тогда и только тогда, когда растёт счётчик ошибок
     * экспортёров. Проверяется на обеих ветках сразу — на общей ветке непредвиденного
     * исключения (конструктор хранилища отказал, цикл не вышел) счётчик и запись обязаны
     * двигаться вместе.
     *
     * <p>Красный на коде до правки: {@code getExporterFailures()} там нет вовсе.
     */
    @Test
    void storageConstructorFailure_recordsFailureAlongsideTheErrorCounter() throws IOException {
        String infoBase = failingExporterInfoBase();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        try (ExportersManager manager = new ExportersManager(configuration,
                storageConstructorFailing("API_KEY authentication requires apiKey"))) {
            manager.setMetrics(new ManagerMetrics(registry, manager));
            manager.start();

            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            String compositeKey = key(infoBase, "S1");
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(compositeKey)),
                    "отказ конструктора хранилища обязан попасть в запись об отказе");

            ExporterFailure failure = manager.getExporterFailures().get(compositeKey);
            assertNotNull(failure);
            assertTrue(failure.reason().contains("API_KEY authentication requires apiKey"),
                    "текст причины обязан нести сообщение исключения, а не только его класс: "
                            + failure.reason());
            assertTrue(failure.consecutiveFailures() >= 1);
            assertNotNull(failure.since());
            assertFalse(failure.lastAttempt().isBefore(failure.since()),
                    "последняя попытка не может предшествовать началу серии");
            assertTrue(errorCount(registry) >= 1,
                    "запись об отказе обязана появляться вместе с ростом счётчика ошибок");
        }
    }

    /**
     * Серия: повторные неуспешные сессии наращивают счётчик попыток, но не сдвигают начало серии.
     * Оператору нужен именно момент, с которого экспортёр перестал писать.
     */
    @Test
    void repeatedFailures_growTheAttemptCountAndKeepTheSeriesStart() throws IOException {
        String infoBase = failingExporterInfoBase();
        configuration.setRestartDelaySec(1);

        try (ExportersManager manager = new ExportersManager(configuration,
                storageConstructorFailing("storage is misconfigured"))) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            String compositeKey = key(infoBase, "S1");
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(compositeKey)));
            Instant since = manager.getExporterFailures().get(compositeKey).since();

            assertTrue(awaitCondition(() ->
                            manager.getExporterFailures().get(compositeKey).consecutiveFailures() >= 2),
                    "повтор неуспешной сессии обязан наращивать счётчик попыток подряд");
            assertEquals(since, manager.getExporterFailures().get(compositeKey).since(),
                    "начало серии не сдвигается на каждой попытке");
        }
    }

    /**
     * Запись переживает выход цикла экспортёра — на этом держатся тикеты 02 и 04:
     * {@code ConfigurationException} выводит цикл, ключ освобождается, и без сохранения записи
     * такой экспортёр исчезал бы с экрана именно тогда, когда сломан сильнее всего.
     */
    @Test
    void failureRecord_survivesExporterLoopExit() throws IOException {
        String infoBase = failingExporterInfoBase();

        try (ExportersManager manager = new ExportersManager(configuration,
                configurationFailing("storage S1 is misconfigured"))) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            assertTrue(awaitCondition(() -> manager.getActiveExporters().isEmpty()),
                    "ConfigurationException обязана вывести цикл экспортёра");
            assertTrue(manager.getExporterFailures().containsKey(key(infoBase, "S1")),
                    "выход цикла не снимает запись об отказе");
        }
    }

    /**
     * Имя информационной базы лежит в записи об отказе и переживает выход цикла: у такого ключа
     * менеджер уже не помнит ни имени, ни хранилища, а сервер обязан показать оператору то имя,
     * которое тот знает, а не basename каталога инфобазы (у кластера 1С это UUID).
     *
     * <p>Вторая половина — что имя обновляется вместе с причиной, не сдвигая начало серии. Состав
     * кластера мог быть перечитан и инфобаза переименована, а серия при этом не прерывалась:
     * запись описывает последнюю попытку целиком. Сценарий достижим ровно потому, что цикл вышел и
     * ключ свободен — тот же ключ поднимается заново с новым именем.
     */
    @Test
    void failureRecord_carriesTheDatabaseName_andRefreshesItWithoutRestartingTheSeries()
            throws IOException {
        String infoBase = failingExporterInfoBase();

        ManualClock clock = new ManualClock();

        try (ExportersManager manager = new ExportersManager(configuration,
                configurationFailing("storage S1 is misconfigured"))) {
            manager.setClock(clock);
            manager.start();
            String compositeKey = key(infoBase, "S1");

            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(compositeKey)));

            ExporterFailure first = manager.getExporterFailures().get(compositeKey);
            assertNotNull(first);
            assertEquals("DB1", first.databaseName(),
                    "запись обязана нести имя информационной базы, а не только причину");

            assertTrue(awaitCondition(() -> manager.getActiveExporters().isEmpty()),
                    "ConfigurationException обязана вывести цикл экспортёра");
            assertTrue(manager.getExporterFailures().containsKey(compositeKey),
                    "имя вместе с записью обязано пережить выход цикла");
            assertEquals("DB1", manager.getExporterFailures().get(compositeKey).databaseName());

            // Та же инфобаза под новым именем: composite key прежний, серия не прерывалась. Поднимает
            // её тот, кто дождался паузы повторной попытки, — как это сделал бы ревайвал.
            clock.advance(Duration.ofSeconds(configuration.getRestartDelaySec()));
            assertTrue(manager.addDirectExporter(infoBase, "DB1-renamed", "S1"));
            assertTrue(awaitCondition(() -> "DB1-renamed".equals(
                            manager.getExporterFailures().get(compositeKey).databaseName())),
                    "имя обязано обновляться вместе с причиной");

            ExporterFailure refreshed = manager.getExporterFailures().get(compositeKey);
            assertNotNull(refreshed);
            assertEquals(first.since(), refreshed.since(),
                    "обновление имени не начинает серию заново");
            assertTrue(refreshed.consecutiveFailures() > first.consecutiveFailures(),
                    "повторная неуспешная сессия обязана нарастить счётчик попыток");
        }
    }

    /** Остановка оператором снимает запись — экспортёр остановлен намеренно, а не сломан. */
    @Test
    void stopExporterByKey_clearsTheFailureRecord() throws IOException {
        String infoBase = failingExporterInfoBase();

        try (ExportersManager manager = new ExportersManager(configuration,
                storageConstructorFailing("storage is misconfigured"))) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            String compositeKey = key(infoBase, "S1");
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(compositeKey)));

            assertTrue(manager.stopExporterByKey(compositeKey));

            assertFalse(manager.getExporterFailures().containsKey(compositeKey),
                    "остановка оператором обязана снять запись об отказе");
        }
    }

    /**
     * Штатная остановка отказом не считается: экспортёр с работающим хранилищем, остановленный
     * оператором, записи об отказе не оставляет. Граница «нам сказали остановиться» уже проведена
     * в коде, и вторая классификация рядом появиться не должна.
     */
    @Test
    void plannedStop_recordsNoFailure() throws IOException {
        String infoBase = failingExporterInfoBase();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        try (ExportersManager manager = new ExportersManager(configuration, _ -> new NoOpEventLogWriter())) {
            manager.setMetrics(new ManagerMetrics(registry, manager));
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            assertTrue(manager.stopExporterByKey(key(infoBase, "S1")));

            assertEquals(Map.of(), manager.getExporterFailures(),
                    "плановая остановка не создаёт записи об отказе");
            assertEquals(0, errorCount(registry),
                    "плановая остановка не растит счётчик ошибок — инвариант обеих сторон");
        }
    }

    /**
     * Причина исчезает, как только экспортёр заработал.
     *
     * <p>Момент снятия — сессия, дошедшая до работы, а не сессия, вернувшая управление: здоровая
     * сессия не возвращается вовсе (цикл экспортёра крутится до отмены), так что второе означало бы
     * красный бейдж навсегда после починки настройки. Тест закрепляет наблюдаемое требование
     * (#83: «причина исчезает после первой успешной сессии»), а не место снятия в коде.
     */
    @Test
    void successfulSession_clearsTheFailureRecord() throws IOException {
        String infoBase = failingExporterInfoBase();
        configuration.setRestartDelaySec(1);
        AtomicBoolean broken = new AtomicBoolean(true);
        StorageFactory flakyFactory = _ -> {
            if (broken.get()) {
                throw new IllegalArgumentException("storage is misconfigured");
            }
            return new NoOpEventLogWriter();
        };

        try (ExportersManager manager = new ExportersManager(configuration, flakyFactory)) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            String compositeKey = key(infoBase, "S1");
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(compositeKey)));

            broken.set(false);

            assertTrue(awaitCondition(() -> !manager.getExporterFailures().containsKey(compositeKey)),
                    "успешная сессия обязана снять причину");
        }
    }

    /**
     * Остановка оператором по пути (не по композитному ключу) — то, чем ходит UI: у экспортёра,
     * чей цикл вышел, ключа в runExporters уже нет, и без отдельного источника кандидатов такая
     * остановка проходила бы мимо записи, оставляя карточку красной навсегда.
     */
    @Test
    void stopByPath_clearsTheFailureOfAnExporterWhoseLoopHasExited() throws IOException {
        String infoBase = failingExporterInfoBase();

        try (ExportersManager manager = new ExportersManager(configuration,
                configurationFailing("storage S1 is misconfigured"))) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            String compositeKey = key(infoBase, "S1");
            assertTrue(awaitCondition(() -> manager.getActiveExporters().isEmpty()),
                    "ConfigurationException обязана вывести цикл экспортёра");
            assertTrue(manager.getExporterFailures().containsKey(compositeKey));

            assertTrue(manager.stopExporterByKey(infoBase),
                    "остановка по пути обязана сообщить, что ей было что забыть");

            assertFalse(manager.getExporterFailures().containsKey(compositeKey),
                    "остановка оператором обязана снять отказ и у ключа, чей цикл вышел");
        }
    }

    /**
     * Ради чего остановка вообще забывает запись: серия начинается заново.
     *
     * <p>Прямо наблюдать «невидимую серию» (причину сняла дошедшая до работы сессия, серия жива)
     * через публичное API нельзя — {@code getExporterFailures()} показывает только видимые записи, и
     * это правильно: внутреннее устройство записи утверждениям не подлежит. Наблюдаемо другое —
     * начало серии у экспортёра, поднятого после остановки, обязано быть новым. Тест краснеет на
     * любой остановке, которая гасит причину, но оставляет серию.
     */
    @Test
    void stopThenRestart_startsANewFailureSeries() throws IOException {
        String infoBase = failingExporterInfoBase();
        configuration.setRestartDelaySec(1);

        try (ExportersManager manager = new ExportersManager(configuration,
                storageConstructorFailing("storage is misconfigured"))) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            String compositeKey = key(infoBase, "S1");
            assertTrue(awaitCondition(() -> {
                        ExporterFailure f = manager.getExporterFailures().get(compositeKey);
                        return f != null && f.consecutiveFailures() >= 2;
                    }),
                    "нужна серия длиннее одной попытки, иначе сбрасывать нечего");
            Instant seriesBeforeStop = manager.getExporterFailures().get(compositeKey).since();

            assertTrue(manager.stopExporterByKey(compositeKey));
            assertFalse(manager.getExporterFailures().containsKey(compositeKey));

            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            assertTrue(awaitCondition(() -> {
                        ExporterFailure f = manager.getExporterFailures().get(compositeKey);
                        return f != null && f.since().isAfter(seriesBeforeStop);
                    }),
                    "после остановки серия обязана начаться заново, а не продолжить прежнюю");
        }
    }

    /** То же по композитному ключу: остановка отчитывается об успехе и гасит карточку. */
    @Test
    void stopByCompositeKey_clearsTheFailureOfAnExporterWhoseLoopHasExited() throws IOException {
        String infoBase = failingExporterInfoBase();

        try (ExportersManager manager = new ExportersManager(configuration,
                configurationFailing("storage S1 is misconfigured"))) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            String compositeKey = key(infoBase, "S1");
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(compositeKey)
                    && manager.getActiveExporters().isEmpty()));

            assertTrue(manager.stopExporterByKey(compositeKey),
                    "остановка по композитному ключу обязана сообщить, что ей было что забыть");
            assertFalse(manager.getExporterFailures().containsKey(compositeKey));
        }
    }

    /**
     * Гейдж отказов возвращается к нулю, как только экспортёр снова заработал (#86).
     *
     * <p>Краснеет на счёте по сериям, а не по показываемым отказам: здоровая сессия не
     * возвращается, серия переживает починку, и такой гейдж остался бы на единице навсегда.
     */
    @Test
    void failingGauge_returnsToZeroOnceTheExporterWorksAgain() throws IOException {
        String infoBase = failingExporterInfoBase();
        configuration.setRestartDelaySec(1);
        AtomicBoolean broken = new AtomicBoolean(true);
        StorageFactory flakyFactory = _ -> {
            if (broken.get()) {
                throw new IllegalArgumentException("storage is misconfigured");
            }
            return new NoOpEventLogWriter();
        };
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        try (ExportersManager manager = new ExportersManager(configuration, flakyFactory)) {
            manager.setMetrics(new ManagerMetrics(registry, manager));
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            assertTrue(awaitCondition(() -> failingGauge(registry) == 1.0),
                    "отказ конструктора хранилища обязан подняться в гейдж");

            broken.set(false);

            assertTrue(awaitCondition(() -> failingGauge(registry) == 0.0),
                    "гейдж обязан вернуться к нулю, как только сессия дошла до работы");
            assertEquals(Map.of(), manager.getExporterFailures(),
                    "число и список отказов обязаны сходиться");
        }
    }

    /**
     * Экспортёр, чей цикл вышел, остаётся в счёте: от него в менеджере осталась одна запись об
     * отказе, и именно его плитка «В отказе» показывает, — гейдж обязан показывать тоже.
     */
    @Test
    void failingCount_includesAnExporterWhoseLoopHasExited() throws IOException {
        String infoBase = failingExporterInfoBase();

        try (ExportersManager manager = new ExportersManager(configuration,
                configurationFailing("storage S1 is misconfigured"))) {
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            assertTrue(awaitCondition(() -> manager.getActiveExporters().isEmpty()
                            && manager.getExporterFailures().containsKey(key(infoBase, "S1"))),
                    "ConfigurationException обязана вывести цикл и оставить запись");
            assertEquals(1, manager.getFailingExportersCount());
        }
    }

    private static double failingGauge(SimpleMeterRegistry registry) {
        io.micrometer.core.instrument.Gauge gauge =
                registry.find("onec.log.manager.exporters.failing").gauge();
        return gauge == null ? Double.NaN : gauge.value();
    }

    private static double errorCount(SimpleMeterRegistry registry) {
        io.micrometer.core.instrument.Counter counter =
                registry.find("onec.log.manager.exporters.errors").counter();
        return counter == null ? 0 : counter.count();
    }

    /** Есть ли исключение {@code type} в цепочке причин записи лога. */
    private static boolean carries(IThrowableProxy proxy, Class<? extends Throwable> type) {
        for (IThrowableProxy p = proxy; p != null; p = p.getCause()) {
            if (p.getClassName().equals(type.getName())) {
                return true;
            }
        }
        return false;
    }

    private static List<String> messages(List<ILoggingEvent> events) {
        return events.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** Хранилище, у которого чтение курсора бросает заданное исключение — на потоке сессии, синхронно. */
    private static final class CursorReadFailing implements EventLogWriter, EventLogPositionReader {
        private final RuntimeException failure;

        CursorReadFailing(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
            throw failure;
        }

        @Override
        public void close() {
            // nothing to release
        }
    }

    // --- #161: одно наблюдение за папками на процесс ---

    /** Журнал инфобазы без кластера, как для {@code addDirectExporter}. */
    private String directInfoBase(String name) throws IOException {
        Path logFolder = tempDir.resolve(name).resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));
        return tempDir.resolve(name).toString();
    }

    /**
     * T25. Несколько ИБ в живом режиме: наблюдение за папками создано один раз, и папки журналов всех ИБ — в нём.
     * Раньше на каждую ИБ шёл свой {@code WatchService} — свой экземпляр inotify и свой поток.
     */
    @Test
    void severalLiveInfoBases_shareOneFolderWatch() throws IOException {
        configureForRouting();
        List<FakeWatch> watches = new CopyOnWriteArrayList<>();
        try (ExportersManager manager = new ExportersManager(configuration, _ -> new NoOpEventLogWriter())) {
            manager.setFolderWatchFactory(FolderWatchHubs.overNewFakes(watches));
            manager.start();
            List<Path> logFolders = new ArrayList<>();
            for (String name : List.of("ib1", "ib2", "ib3")) {
                String path = directInfoBase(name);
                assertTrue(manager.addDirectExporter(path, name.toUpperCase(java.util.Locale.ROOT), "S1"));
                logFolders.add(Path.of(path, "1Cv8Log").toAbsolutePath().normalize());
            }

            assertEquals(1, watches.size(), "одно наблюдение на процесс");
            FakeWatch watch = watches.getFirst();
            assertTrue(awaitCondition(() -> logFolders.stream().allMatch(f -> !watch.registrations(f).isEmpty())),
                    "папки журналов всех ИБ — в общем наблюдении: " + watch.registrations());
            assertEquals(1, watches.size());
        }
    }

    /** T26. {@code stop()} закрывает наблюдение за папками; {@code start()} после {@code stop()} создаёт новое. */
    @Test
    void stop_closesTheFolderWatch_andStartCreatesANewOne() {
        List<FakeWatch> watches = new CopyOnWriteArrayList<>();
        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.setFolderWatchFactory(FolderWatchHubs.overNewFakes(watches));
            manager.start();
            assertEquals(1, watches.size(), "наблюдение создаётся на старте, и без каталогов кластеров");

            manager.stop();
            assertTrue(watches.getFirst().isClosed(), "остановка закрывает наблюдение");

            manager.start();
            assertEquals(2, watches.size(), "новый старт — новое наблюдение");
            assertFalse(watches.get(1).isClosed());
        }
    }

    /**
     * T40 (ревью р.2). Экспортёр, запрошенный, пока {@code start()} создаёт наблюдение за папками, не запускается:
     * исполнителя ещё нет. Исполнитель создавался раньше наблюдения, и сессия из этого окна всю жизнь держала свой
     * {@code WatchService}.
     */
    @Test
    void exporterRequestedWhileTheFolderWatchIsCreated_doesNotStart() throws IOException {
        configureForRouting();
        String path = directInfoBase("ib1");
        Path logFolder = Path.of(path, "1Cv8Log").toAbsolutePath().normalize();
        List<FakeWatch> watches = new CopyOnWriteArrayList<>();
        java.util.function.Supplier<com.onec.log.manager.watch.FolderWatchHub> fakes =
                FolderWatchHubs.overNewFakes(watches);
        AtomicReference<Boolean> startedInTheWindow = new AtomicReference<>();
        try (ExportersManager manager = new ExportersManager(configuration, _ -> new NoOpEventLogWriter())) {
            manager.setFolderWatchFactory(() -> {
                startedInTheWindow.set(manager.addDirectExporter(path, "IB1", "S1"));
                return fakes.get();
            });
            manager.start();

            assertEquals(Boolean.FALSE, startedInTheWindow.get(), "до исполнителя экспортёр не запускается");
            assertTrue(manager.addDirectExporter(path, "IB1", "S1"));
            FakeWatch watch = watches.getFirst();
            assertTrue(awaitCondition(() -> !watch.registrations(logFolder).isEmpty()),
                    "после старта — в общем наблюдении: " + watch.registrations());
        }
    }

    private static java.util.function.Supplier<com.onec.log.manager.watch.FolderWatchHub> deadFolderWatch() {
        return () -> FolderWatchHubs.failingToOpen(
                new IOException("User limit of inotify instances reached or too many open files"));
    }

    /**
     * T33. Общее наблюдение не создалось на старте: экспортёры баз кластера запущены, каталог — в мёртвых. Раньше
     * отказ {@code WatchService} валил конструктор наблюдателя, и кластер не экспортировался вовсе.
     */
    @Test
    void deadFolderWatchOnStart_startsTheClusterExporters_andShowsTheFolderAsDead() throws IOException {
        Path cluster = createCluster("cluster", "uuid1", "DB1");
        configureForRouting();
        configuration.setClstFolders(List.of(clstFolderOf(cluster)));
        try (ExportersManager manager = new ExportersManager(configuration, _ -> new NoOpEventLogWriter())) {
            manager.setFolderWatchFactory(deadFolderWatch());
            manager.start();

            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() == 1), "экспортёр базы кластера запущен");
            assertEquals(List.of(cluster.toString()), manager.getDeadWatcherFolders());
        }
    }

    /**
     * T34. То же через {@code addClstFolder}: без исключения, экспортёры запущены, каталог — в мёртвых. Раньше
     * регистрация получала отказ.
     */
    @Test
    void deadFolderWatch_addClstFolderStartsTheExporters_andShowsTheFolderAsDead() throws IOException {
        Path cluster = createCluster("cluster", "uuid1", "DB1");
        configureForRouting();
        try (ExportersManager manager = new ExportersManager(configuration, _ -> new NoOpEventLogWriter())) {
            manager.setFolderWatchFactory(deadFolderWatch());
            manager.start();

            int started = assertDoesNotThrow(() -> manager.addClstFolder(clstFolderOf(cluster)));

            assertEquals(1, started);
            assertTrue(awaitCondition(() -> manager.getActiveExportersCount() == 1));
            assertEquals(List.of(cluster.toString()), manager.getDeadWatcherFolders());
        }
    }

    /** T35. Два каталога кластеров и их ИБ: наблюдение за папками создано один раз, и каталоги — в нём. */
    @Test
    void twoClusters_shareOneFolderWatch() throws IOException {
        Path first = createCluster("cluster1", "uuid1", "DB1");
        Path second = createCluster("cluster2", "uuid2", "DB2");
        configureForRouting();
        configuration.setClstFolders(List.of(clstFolderOf(first), clstFolderOf(second)));
        List<FakeWatch> watches = new CopyOnWriteArrayList<>();
        try (ExportersManager manager = new ExportersManager(configuration, _ -> new NoOpEventLogWriter())) {
            manager.setFolderWatchFactory(FolderWatchHubs.overNewFakes(watches));
            manager.start();

            assertEquals(1, watches.size(), "одно наблюдение на процесс");
            FakeWatch watch = watches.getFirst();
            List<Path> folders = List.of(first, second,
                    first.resolve("uuid1").resolve("1Cv8Log"), second.resolve("uuid2").resolve("1Cv8Log"));
            assertTrue(awaitCondition(() -> folders.stream().allMatch(f -> !watch.registrations(f).isEmpty())),
                    "каталоги кластеров и папки журналов их ИБ — в общем наблюдении: " + watch.registrations());
            assertEquals(List.of(), manager.getDeadWatcherFolders());
        }
    }
}
