package com.onec.log.server.service;

import com.onec.log.core.StorageType;
import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.DynamicStorageConfig;
import com.onec.log.manager.ExporterFailure;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ExporterStatusDto;
import com.onec.log.server.dto.StatusDto;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.starter.OnecLogProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ExportStatusServiceTest {

    @Mock
    private ExportersManager exportersManager;

    @Mock
    private StorageService storageService;

    private MeterRegistry meterRegistry;

    private ExportStatusService exportStatusService;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        OnecLogProperties properties = createPropertiesWithClickHouse();
        exportStatusService = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.empty(), meterRegistry, properties);
    }

    /**
     * Red without the memoised snapshot: {@code calculateTotalRate} consumes its baseline with
     * {@code getAndSet}, so two concurrent callers — the 2-second broadcaster and any
     * {@code GET /api/status} — ate each other's baseline. The second measured a sub-millisecond
     * window and reported {@code eventsPerSecond ≈ 0}, and the first was left with the same ruined
     * baseline, so the rate stayed at zero for as long as the dashboard was open.
     *
     * <p>{@code @RepeatedTest} because the window is narrow: one pass is not evidence.
     */
    @org.junit.jupiter.api.RepeatedTest(20)
    void getStatus_concurrentCallers_doNotZeroTheRate() throws Exception {
        when(exportersManager.getActiveExporters()).thenReturn(Collections.emptySet());
        Counter exported = Counter.builder("onec.log.events.exported")
                .tag("exporter", "e1")
                .register(meterRegistry);

        exported.increment(1_000);
        exportStatusService.getStatus();                 // establishes the baseline

        Thread.sleep(30);                                // a measurable window
        exported.increment(5_000);

        // Force a recompute: both callers arrive after the cache has expired.
        Thread.sleep(java.time.Duration.ofNanos(ExportStatusService.CACHE_TTL_NANOS).toMillis() + 20);

        int threads = 4;
        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.CountDownLatch(threads);
        var rates = new java.util.concurrent.CopyOnWriteArrayList<Double>();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        rates.add(exportStatusService.getStatus().getEventsPerSecond());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS), "потоки не уложились в таймаут");
        }

        assertEquals(threads, rates.size());
        assertTrue(rates.stream().allMatch(r -> r > 0.0),
                "конкурентные вызовы обнулили rate: " + rates);
    }

    /**
     * Red before the lock: on a cold cache the CAS loser fell through into {@code computeStatus()}
     * instead of returning, so every concurrent caller recomputed — the same destructive read of the
     * rate baseline the cache exists to remove — and each of them cleared, in its {@code finally}, a
     * flag it had never taken, letting the next caller in while the owner was still computing.
     *
     * <p>The window is the cold start specifically, which is the worst possible moment: the broadcaster's
     * first tick and the operator opening the dashboard arrive together. {@code getStatus_concurrentCallers_doNotZeroTheRate}
     * does not reach it — it deliberately warms the cache first.
     *
     * <p>The seam is {@code getActiveExporters()}: {@code computeStatus()} calls it exactly once, so
     * counting entries there counts recomputes.
     */
    @Test
    void getStatus_onAColdCache_recomputesOnlyOnce() throws Exception {
        int threads = 4;
        var inside = new java.util.concurrent.atomic.AtomicInteger();
        var maxConcurrent = new java.util.concurrent.atomic.AtomicInteger();
        var recomputes = new java.util.concurrent.atomic.AtomicInteger();
        when(exportersManager.getActiveExporters()).thenAnswer(inv -> {
            recomputes.incrementAndGet();
            int concurrent = inside.incrementAndGet();
            maxConcurrent.accumulateAndGet(concurrent, Math::max);
            try {
                Thread.sleep(50);           // wide enough for the others to pile up
                return Collections.emptySet();
            } finally {
                inside.decrementAndGet();
            }
        });

        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.CountDownLatch(threads);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        exportStatusService.getStatus();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS), "потоки не уложились в таймаут");
        }

        assertEquals(1, maxConcurrent.get(),
                "пересчёт обязан быть взаимно исключающим даже на пустом кэше");
        assertEquals(1, recomputes.get(),
                "проигравшие обязаны дождаться снимка, а не считать свой: " + recomputes.get() + " пересчётов");
    }

    /**
     * Red with an unbounded {@code lock()} in the cold branch: a caller would park for as long as the
     * recompute takes, and on a cold cache that is every waiting {@code /api/status}, not just one.
     * {@code computeStatus()} walks the meter registry and the exporter manager — fast today, but the
     * endpoint must degrade rather than hang if either ever blocks.
     *
     * <p>The first recompute is made to take far longer than {@code COLD_START_WAIT_MS}; the second
     * caller must come back well before it finishes, having computed its own snapshot instead of
     * waiting. That is the deliberate trade: a noisy first rate sample beats an unavailable endpoint.
     */
    @Test
    void getStatus_onAColdCache_doesNotParkBehindAStalledRecompute() throws Exception {
        long stallMs = 3_000;
        var firstCall = new java.util.concurrent.atomic.AtomicBoolean(true);
        var ownerEntered = new java.util.concurrent.CountDownLatch(1);
        when(exportersManager.getActiveExporters()).thenAnswer(inv -> {
            if (firstCall.compareAndSet(true, false)) {
                ownerEntered.countDown();
                Thread.sleep(stallMs);
            }
            return Collections.emptySet();
        });

        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            pool.submit(() -> exportStatusService.getStatus());
            assertTrue(ownerEntered.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "владелец не вошёл в пересчёт");

            long startNanos = System.nanoTime();
            var second = pool.submit(() -> exportStatusService.getStatus());
            StatusDto status = second.get(5, java.util.concurrent.TimeUnit.SECONDS);
            long elapsedMs = java.time.Duration.ofNanos(System.nanoTime() - startNanos).toMillis();

            assertNotNull(status, "второй вызов обязан вернуть снимок, а не null");
            assertTrue(elapsedMs < stallMs / 2,
                    "второй вызов ждал застрявший пересчёт " + elapsedMs + " мс вместо деградации после "
                            + ExportStatusService.COLD_START_WAIT_MS + " мс");
        }
    }

    @Test
    void getStatus_ShouldReturnRunning_WhenExportersAreActive() {
        when(exportersManager.getActiveExporters()).thenReturn(Set.of("exporter1"));

        StatusDto status = exportStatusService.getStatus();

        assertEquals("RUNNING", status.getStatus());
        assertEquals(-1.0, status.getProgress());
    }

    @Test
    void getStatus_ShouldDistinguishRunningAndWaitingExporters() {
        when(exportersManager.getActiveExporters())
                .thenReturn(Set.of("exp1", "exp2", "exp3", "exp4", "exp5"));
        when(exportersManager.getRunningExportersCount()).thenReturn(3);

        StatusDto status = exportStatusService.getStatus();

        assertEquals(3, status.getActiveExporters(), "activeExporters should equal running count");
        assertEquals(5, status.getTotalExporters(), "totalExporters should equal all exporters");
        assertEquals(2, status.getWaitingExporters(), "waitingExporters = total - running");
    }

    @Test
    void getStatus_ShouldReturnZeroWaiting_WhenAllExportersRunning() {
        when(exportersManager.getActiveExporters()).thenReturn(Set.of("exp1", "exp2"));
        when(exportersManager.getRunningExportersCount()).thenReturn(2);

        StatusDto status = exportStatusService.getStatus();

        assertEquals(2, status.getActiveExporters());
        assertEquals(2, status.getTotalExporters());
        assertEquals(0, status.getWaitingExporters());
    }

    /**
     * Экспортёр, чей цикл вышел, попадает в список и в {@code totalExporters}, но «сервер что-то
     * экспортирует» от этого правдой не становится: сессии у него нет. Верхнеуровневое поле обязано
     * остаться тем же, чем было до появления третьего источника, — иначе состояние, дававшее
     * {@code IDLE}, стало бы зелёным {@code RUNNING} ровно тогда, когда не работает ничего.
     */
    @Test
    void getStatus_ShouldStayIdle_WhenEveryExporterIsFailingWithAnExitedLoop() {
        Instant now = Instant.now();
        when(exportersManager.getActiveExporters()).thenReturn(Collections.emptySet());
        when(exportersManager.getExporterFailures()).thenReturn(Map.of(
                "/path/to/testdb|S1",
                new ExporterFailure("testdb", "ConfigurationException: Storage not found: S1", now, now, 1)));

        StatusDto status = exportStatusService.getStatus();

        assertEquals("IDLE", status.getStatus(),
                "отказавший экспортёр без живой сессии не делает сервер работающим");
        assertEquals(0.0, status.getProgress());
        assertEquals(1, status.getTotalExporters(), "но в списке он обязан быть");
        assertEquals(1, status.getFailingExporters());
        assertEquals(0, status.getActiveExporters());
        assertEquals("ERROR", status.getExporters().getFirst().getStatus());
    }

    @Test
    void getStatus_ShouldReturnIdle_WhenNoExportersAreActive() {
        when(exportersManager.getActiveExporters()).thenReturn(Collections.emptySet());

        StatusDto status = exportStatusService.getStatus();

        assertEquals("IDLE", status.getStatus());
        assertEquals(0.0, status.getProgress());
    }

    @Test
    void getStatus_ShouldReturnIdle_WhenNoManagerConfigured() {
        OnecLogProperties properties = createPropertiesWithClickHouse();
        var serviceWithoutManager = new ExportStatusService(
                Optional.empty(), Optional.empty(), Optional.empty(), meterRegistry, properties);

        StatusDto status = serviceWithoutManager.getStatus();

        assertEquals("IDLE", status.getStatus());
        assertEquals(0.0, status.getProgress());
    }

    @Test
    void getStatus_ShouldReturnStorageTypeFromMetrics() {
        Counter.builder("onec.log.events.exported")
                .tag("destination", "elasticsearch")
                .register(meterRegistry)
                .increment(100);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        StatusDto status = exportStatusService.getStatus();

        assertNotNull(status.getExporters());
        assertEquals(1, status.getExporters().size());
        assertEquals("Elasticsearch", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldFallbackToConfiguredStorageType_WhenNoMetrics() {
        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        StatusDto status = exportStatusService.getStatus();

        assertNotNull(status.getExporters());
        assertEquals(1, status.getExporters().size());
        assertEquals("ClickHouse", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldReturnLokiStorageType_WhenLokiEnabled() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getLoki().setEnabled(true);
        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.empty(), meterRegistry, properties);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        StatusDto status = service.getStatus();

        assertEquals("Loki", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldReturnCorrectProcessedEvents() {
        Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .register(meterRegistry)
                .increment(500);

        when(exportersManager.getActiveExporters()).thenReturn(Collections.emptySet());

        StatusDto status = exportStatusService.getStatus();

        assertEquals(500, status.getProcessedEvents());
    }

    @Test
    void getStatus_ShouldCalculateEventsPerSecond() {
        Counter counter = Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .register(meterRegistry);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        counter.increment(100);
        exportStatusService.getStatus();

        counter.increment(200);
        StatusDto status = exportStatusService.getStatus();

        assertTrue(status.getEventsPerSecond() >= 0,
                "eventsPerSecond should be non-negative");
    }

    @Test
    void getStatus_ShouldCalculateExporterEventsPerSecond() {
        Counter counter = Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .register(meterRegistry);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        counter.increment(100);
        exportStatusService.getStatus();

        counter.increment(200);
        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exporterStatus = status.getExporters().getFirst();
        assertTrue(exporterStatus.getEventsPerSecond() >= 0,
                "exporter eventsPerSecond should be non-negative");
    }

    @Test
    void getStatus_ShouldReturnZeroRate_WhenNoCounterIncrement() {
        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        exportStatusService.getStatus();
        StatusDto status = exportStatusService.getStatus();

        assertEquals(0.0, status.getEventsPerSecond());
    }

    @Test
    void getStatus_ShouldExtractDatabaseName_FromPath() {
        when(exportersManager.getActiveExporters())
                .thenReturn(Set.of("/opt/1c/bases/accounting"));

        StatusDto status = exportStatusService.getStatus();

        assertEquals("accounting", status.getExporters().getFirst().getName());
    }

    @Test
    void getStatus_ShouldSumMultipleCounters() {
        Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .register(meterRegistry)
                .increment(300);
        Counter.builder("onec.log.events.lost")
                .tag("destination", "clickhouse")
                .register(meterRegistry)
                .increment(5);

        when(exportersManager.getActiveExporters()).thenReturn(Collections.emptySet());

        StatusDto status = exportStatusService.getStatus();

        assertEquals(300, status.getProcessedEvents());
        assertEquals(5, status.getLostEvents());
    }

    @Test
    void getStatus_ShouldSumCountersAcrossDestinations() {
        Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .register(meterRegistry)
                .increment(300);
        Counter.builder("onec.log.events.exported")
                .tag("destination", "loki")
                .register(meterRegistry)
                .increment(200);

        when(exportersManager.getActiveExporters()).thenReturn(Collections.emptySet());

        StatusDto status = exportStatusService.getStatus();

        assertEquals(500, status.getProcessedEvents());
    }

    @Test
    void getStatus_ShouldUseDatabaseNameFromMapping() {
        String path = "/opt/1c/bases/e153ec9b-53b8-4567-89ab-cdef01234567";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(path));
        when(exportersManager.getExporterDatabaseNames())
                .thenReturn(Map.of(path, "Бухгалтерия"));

        StatusDto status = exportStatusService.getStatus();

        assertEquals("Бухгалтерия", status.getExporters().getFirst().getName());
    }

    @Test
    void getStatus_ShouldFallbackToPathExtraction_WhenNoMapping() {
        String path = "/opt/1c/bases/accounting";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(path));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of());

        StatusDto status = exportStatusService.getStatus();

        assertEquals("accounting", status.getExporters().getFirst().getName());
    }

    @Test
    void getStatus_ShouldResolveStorageTypeFromActiveStorageProvider() {
        OnecLogProperties properties = new OnecLogProperties();
        ActiveStorageProvider provider = () -> Optional.of(
                new DynamicStorageConfig("file", null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, "/tmp/out", "json", 100L, true, null, null));
        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.of(provider), Optional.empty(), meterRegistry, properties);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/db"));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of());

        StatusDto status = service.getStatus();

        assertEquals("File", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldReturnFileStorageType_WhenFileEnabled() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getFile().setEnabled(true);
        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.empty(), meterRegistry, properties);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/db"));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of());

        StatusDto status = service.getStatus();

        assertEquals("File", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldReturnVictoriaLogsStorageType_WhenVictoriaLogsEnabled() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getVictorialogs().setEnabled(true);
        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.empty(), meterRegistry, properties);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/db"));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of());

        StatusDto status = service.getStatus();

        assertEquals("VictoriaLogs", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldPopulateLastExport_WhenEventsExported() {
        Counter counter = Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .register(meterRegistry);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        Instant before = Instant.now();
        counter.increment(100);
        StatusDto status = exportStatusService.getStatus();
        Instant after = Instant.now();

        ExporterStatusDto exporterStatus = status.getExporters().getFirst();
        Instant lastExport = exporterStatus.getLastExport();
        assertNotNull(lastExport,
                "lastExport should be populated as Instant when events are exported");
        assertFalse(lastExport.isBefore(before) || lastExport.isAfter(after),
                "lastExport should fall within the call window [" + before + ", " + after + "], got: " + lastExport);
    }

    @Test
    void getStatus_ShouldReturnNullLastExport_WhenNoEventsExported() {
        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exporterStatus = status.getExporters().getFirst();
        assertNull(exporterStatus.getLastExport());
    }

    @Test
    void getStatus_ShouldShowDifferentLastExport_ForDifferentExporters() {
        // Register counters with exporter tag for two different exporters
        Counter db1Counter = Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .tag("exporter", "db1")
                .register(meterRegistry);
        Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .tag("exporter", "db2")
                .register(meterRegistry);

        when(exportersManager.getActiveExporters())
                .thenReturn(Set.of("/path/to/db1", "/path/to/db2"));
        when(exportersManager.getExporterDatabaseNames())
                .thenReturn(Map.of("/path/to/db1", "db1", "/path/to/db2", "db2"));

        db1Counter.increment(100);
        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exp1 = status.getExporters().stream()
                .filter(e -> "db1".equals(e.getName())).findFirst().orElseThrow();
        ExporterStatusDto exp2 = status.getExporters().stream()
                .filter(e -> "db2".equals(e.getName())).findFirst().orElseThrow();

        // db1 should have non-null lastExport (exported events > 0)
        assertNotNull(exp1.getLastExport(),
                "db1 should have non-null lastExport after exporting events");
        // db2 should have null lastExport (no events exported)
        assertNull(exp2.getLastExport(),
                "db2 should have null lastExport since it exported no events");
    }

    @Test
    void getStatus_ShouldReturnQueueFill_WhenGaugesRegistered() {
        String path = "/opt/1c/bases/testdb";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(path));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of());

        Gauge.builder("onec.log.queue.size", () -> 50)
                .tag("exporter", "testdb")
                .register(meterRegistry);
        Gauge.builder("onec.log.queue.capacity", () -> 100)
                .tag("exporter", "testdb")
                .register(meterRegistry);

        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exporter = status.getExporters().getFirst();
        assertEquals(0.5, exporter.getQueueFill(), 0.01);
    }

    @Test
    void getStatus_ShouldReturnZeroQueueFill_WhenNoGauges() {
        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exporter = status.getExporters().getFirst();
        assertEquals(0.0, exporter.getQueueFill());
    }

    @Test
    void getStatus_ShouldReturnWaiting_WhenExporterNotInRunningKeys() {
        String path = "/path/to/testdb";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(path));
        when(exportersManager.getRunningExporterKeys()).thenReturn(Set.of());

        StatusDto status = exportStatusService.getStatus();

        assertEquals("WAITING", status.getExporters().getFirst().getStatus());
    }

    @Test
    void getStatus_ShouldReturnRunningStatus_WhenExporterInRunningKeys() {
        String path = "/path/to/testdb";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(path));
        when(exportersManager.getRunningExporterKeys()).thenReturn(Set.of(path));

        StatusDto status = exportStatusService.getStatus();

        assertEquals("RUNNING", status.getExporters().getFirst().getStatus());
    }

    @Test
    void getStatus_ShouldNotFallbackToGlobalRate_WhenExporterCounterExistsWithZero() {
        // Global counter without exporter tag has value 500
        Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .register(meterRegistry)
                .increment(500);
        // Exporter-specific counter exists but has value 0
        Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .tag("exporter", "testdb")
                .register(meterRegistry);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        // First call initializes snapshot
        exportStatusService.getStatus();
        // Second call calculates rate — should be 0 because exporter counter didn't increment
        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exporter = status.getExporters().getFirst();
        assertEquals(0.0, exporter.getEventsPerSecond(),
                "Rate should be 0 for exporter with initialized but empty counter, not from global sum");
    }

    @Test
    void getStatus_ShouldShowDifferentStorageTypes_ForDifferentExporters() {
        Counter.builder("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .tag("exporter", "db1")
                .register(meterRegistry)
                .increment(100);
        Counter.builder("onec.log.events.exported")
                .tag("destination", "loki")
                .tag("exporter", "db2")
                .register(meterRegistry)
                .increment(200);

        when(exportersManager.getActiveExporters())
                .thenReturn(Set.of("/path/to/db1", "/path/to/db2"));
        when(exportersManager.getExporterDatabaseNames())
                .thenReturn(Map.of("/path/to/db1", "db1", "/path/to/db2", "db2"));

        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exp1 = status.getExporters().stream()
                .filter(e -> "db1".equals(e.getName())).findFirst().orElseThrow();
        ExporterStatusDto exp2 = status.getExporters().stream()
                .filter(e -> "db2".equals(e.getName())).findFirst().orElseThrow();

        assertEquals("ClickHouse", exp1.getStorage(),
                "db1 should have ClickHouse storage from its exporter-specific counter");
        assertEquals("Loki", exp2.getStorage(),
                "db2 should have Loki storage from its exporter-specific counter");
    }

    @Test
    void getStatus_ShouldResolveStorageFromStorageIds() {
        String path = "/path/to/db";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(path));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of());
        when(exportersManager.getExporterStorageIds())
                .thenReturn(Map.of(path, "clickhouse-abc123"));
        when(storageService.findById("clickhouse-abc123"))
                .thenReturn(Optional.of(StorageDto.builder().id("clickhouse-abc123").name("Prod ClickHouse").build()));

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(),
                Optional.of(storageService), meterRegistry, createPropertiesWithClickHouse());

        StatusDto status = service.getStatus();

        assertEquals("Prod ClickHouse", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldFallbackToStorageIdType_WhenStorageServiceEmpty() {
        String path = "/path/to/db";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(path));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of());
        when(exportersManager.getExporterStorageIds())
                .thenReturn(Map.of(path, "elasticsearch-abc123"));
        when(storageService.findById("elasticsearch-abc123")).thenReturn(Optional.empty());

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(),
                Optional.of(storageService), meterRegistry, createPropertiesWithClickHouse());

        StatusDto status = service.getStatus();

        assertEquals("Elasticsearch", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldShowSeparateExportersPerStorage() {
        String key1 = "/path/to/db|clickhouse-aaa";
        String key2 = "/path/to/db|loki-bbb";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(key1, key2));
        when(exportersManager.getExporterDatabaseNames())
                .thenReturn(Map.of(key1, "db", key2, "db"));
        when(exportersManager.getExporterStorageIds())
                .thenReturn(Map.of(key1, "clickhouse-aaa", key2, "loki-bbb"));
        when(storageService.findById("clickhouse-aaa"))
                .thenReturn(Optional.of(StorageDto.builder().id("clickhouse-aaa").name("CH Prod").build()));
        when(storageService.findById("loki-bbb"))
                .thenReturn(Optional.of(StorageDto.builder().id("loki-bbb").name("Loki Dev").build()));

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(),
                Optional.of(storageService), meterRegistry, createPropertiesWithClickHouse());

        StatusDto status = service.getStatus();

        assertEquals(2, status.getExporters().size());
    }

    @ParameterizedTest
    @CsvSource({
            "opensearch-deadbeef, OpenSearch",
            "clickhouse-abc123,   ClickHouse",
            "loki-0a1b2c,        Loki",
            "my-custom-storage,   my-custom-storage",
            "my-clickhouse-abc123, my-clickhouse",
    })
    void getStatus_ShouldExtractTypeFromStorageId(String storageId, String expectedStorage) {
        String path = "/path/to/db";
        when(exportersManager.getActiveExporters()).thenReturn(Set.of(path));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of());
        when(exportersManager.getExporterStorageIds())
                .thenReturn(Map.of(path, storageId));

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(),
                Optional.empty(), meterRegistry, createPropertiesWithClickHouse());

        StatusDto status = service.getStatus();

        assertEquals(expectedStorage, status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldExposeRegistrationLaunchFailureOnDashboard() {
        var launchFailureStore = new RegistrationLaunchFailureStore();
        launchFailureStore.recordFailure(
                "folder-abc123",
                "/mnt/unmounted-cluster",
                java.util.List.of("clickhouse-aaa"),
                new com.onec.log.core.exception.ConfigurationException(
                        "Cluster folder does not exist: /mnt/unmounted-cluster"));
        when(storageService.findById("clickhouse-aaa"))
                .thenReturn(Optional.of(StorageDto.builder().id("clickhouse-aaa").name("CH Prod").build()));

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.of(storageService),
                Optional.of(launchFailureStore), meterRegistry, createPropertiesWithClickHouse());

        StatusDto status = service.getStatus();

        assertEquals("IDLE", status.getStatus());
        assertEquals(1, status.getFailingExporters());
        assertEquals(1, status.getTotalExporters());
        assertTrue(status.getLastError().contains("Cluster folder does not exist"));
        ExporterStatusDto row = status.getExporters().getFirst();
        assertEquals("folder-abc123", row.getKey());
        assertEquals("/mnt/unmounted-cluster", row.getName());
        assertEquals("CH Prod", row.getStorage());
        assertEquals("ERROR", row.getStatus());
        assertEquals("ConfigurationException: Cluster folder does not exist: /mnt/unmounted-cluster",
                row.getLastError());
        assertNotNull(row.getFailureSince());
        assertEquals(1, row.getConsecutiveFailures());
    }

    @Test
    void getStatus_ShouldExposeFailureSinceAndConsecutiveFailures_andNullWhenHealthy() {
        Instant since = Instant.parse("2026-09-24T09:05:12Z");
        Instant lastAttempt = Instant.parse("2026-09-24T09:10:12Z");
        String failingKey = "/path/failing|s1";
        String exitedKey = "/path/exited|s1";
        String healthyKey = "/path/healthy|s1";

        when(exportersManager.getActiveExporters()).thenReturn(Set.of(failingKey, healthyKey));
        when(exportersManager.getRunningExporterKeys()).thenReturn(Set.of(healthyKey));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of(
                failingKey, "FailingDB", healthyKey, "HealthyDB"));
        when(exportersManager.getExporterFailures()).thenReturn(Map.of(
                failingKey, new ExporterFailure("FailingDB", "IllegalArgumentException: bad key", since, lastAttempt, 3),
                exitedKey, new ExporterFailure("ExitedDB", "ConfigurationException: Storage not found", since, lastAttempt, 5)
        ));

        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto failingRow = status.getExporters().stream()
                .filter(e -> failingKey.equals(e.getKey())).findFirst().orElseThrow();
        assertEquals(since, failingRow.getFailureSince());
        assertEquals(3, failingRow.getConsecutiveFailures());

        ExporterStatusDto exitedRow = status.getExporters().stream()
                .filter(e -> exitedKey.equals(e.getKey())).findFirst().orElseThrow();
        assertEquals(since, exitedRow.getFailureSince());
        assertEquals(5, exitedRow.getConsecutiveFailures());

        ExporterStatusDto healthyRow = status.getExporters().stream()
                .filter(e -> healthyKey.equals(e.getKey())).findFirst().orElseThrow();
        assertNull(healthyRow.getFailureSince());
        assertNull(healthyRow.getConsecutiveFailures());
    }

    @Test
    void getStatus_ShouldReportWatchersReadFailedCount() {
        when(exportersManager.getFailingReadWatchersCount()).thenReturn(2);

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.empty(),
                meterRegistry, createPropertiesWithClickHouse());

        StatusDto status = service.getStatus();

        assertEquals(2, status.getWatchersReadFailed());
    }

    @Test
    void getStatus_ShouldRespectPreferredStorageFromPropertiesWhenNoMetricsYet() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getClickhouse().setEnabled(true);
        properties.getElasticsearch().setEnabled(true);
        properties.getExporter().setPreferredStorage(StorageType.ELASTICSEARCH);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/db"));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of("/path/to/db", "db"));

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.empty(),
                meterRegistry, properties);

        StatusDto status = service.getStatus();

        assertEquals("Elasticsearch", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldFallbackToOrderWhenPreferredStorageIsDisabled() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getClickhouse().setEnabled(true);
        properties.getExporter().setPreferredStorage(StorageType.OPENSEARCH);

        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/db"));
        when(exportersManager.getExporterDatabaseNames()).thenReturn(Map.of("/path/to/db", "db"));

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.empty(),
                meterRegistry, properties);

        StatusDto status = service.getStatus();

        assertEquals("ClickHouse", status.getExporters().getFirst().getStorage());
    }

    @Test
    void getStatus_ShouldWalkMeterRegistryOnceRegardlessOfActiveExporterCount() {
        MeterRegistry spyRegistry = spy(new SimpleMeterRegistry());
        Set<String> activeKeys = new java.util.LinkedHashSet<>();
        Map<String, String> dbNames = new java.util.HashMap<>();
        int count = 20;
        for (int i = 1; i <= count; i++) {
            String key = "/opt/1c/bases/db" + i;
            String name = "db" + i;
            activeKeys.add(key);
            dbNames.put(key, name);
            Counter.builder("onec.log.events.exported")
                    .tag("destination", "clickhouse")
                    .tag("exporter", name)
                    .register(spyRegistry)
                    .increment(i * 10L);
            final int filled = i;
            Gauge.builder("onec.log.queue.size", () -> filled)
                    .tag("exporter", name)
                    .register(spyRegistry);
            Gauge.builder("onec.log.queue.capacity", () -> 100)
                    .tag("exporter", name)
                    .register(spyRegistry);
        }
        Counter.builder("onec.log.events.lost")
                .tag("destination", "clickhouse")
                .register(spyRegistry)
                .increment(7);

        when(exportersManager.getActiveExporters()).thenReturn(activeKeys);
        when(exportersManager.getRunningExporterKeys()).thenReturn(activeKeys);
        when(exportersManager.getRunningExportersCount()).thenReturn(count);
        when(exportersManager.getExporterDatabaseNames()).thenReturn(dbNames);

        var service = new ExportStatusService(
                Optional.of(exportersManager), Optional.empty(), Optional.empty(),
                spyRegistry, createPropertiesWithClickHouse());

        StatusDto status = service.getStatus();

        // Инвариант #95: один проход по реестру независимо от числа строк N, без построчных find().
        verify(spyRegistry, times(1)).forEachMeter(any());
        verify(spyRegistry, never()).find(anyString());
        verify(spyRegistry, never()).getMeters();

        assertEquals(count, status.getExporters().size());
        assertEquals(2100L, status.getProcessedEvents());
        assertEquals(7L, status.getLostEvents());
        ExporterStatusDto db10 = status.getExporters().stream()
                .filter(e -> "db10".equals(e.getName())).findFirst().orElseThrow();
        assertEquals(0.10, db10.getQueueFill(), 0.001);
        assertEquals("ClickHouse", db10.getStorage());
    }

    private static OnecLogProperties createPropertiesWithClickHouse() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getClickhouse().setEnabled(true);
        return properties;
    }
}
