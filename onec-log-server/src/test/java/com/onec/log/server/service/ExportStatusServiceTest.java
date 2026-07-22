package com.onec.log.server.service;

import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.DynamicStorageConfig;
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
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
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

        counter.increment(100);
        exportStatusService.getStatus();

        counter.increment(200);
        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exporterStatus = status.getExporters().getFirst();
        assertFalse(exporterStatus.getLastExport().isEmpty(),
                "lastExport should not be empty when events are being exported");
        assertTrue(exporterStatus.getLastExport().contains("назад"),
                "lastExport should contain relative time");
    }

    @Test
    void getStatus_ShouldReturnEmptyLastExport_WhenNoEventsExported() {
        when(exportersManager.getActiveExporters()).thenReturn(Set.of("/path/to/testdb"));

        exportStatusService.getStatus();
        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exporterStatus = status.getExporters().getFirst();
        assertEquals("", exporterStatus.getLastExport());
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

        // First call initializes snapshots
        db1Counter.increment(100);
        exportStatusService.getStatus();

        // Only db1 gets new events
        db1Counter.increment(200);
        StatusDto status = exportStatusService.getStatus();

        ExporterStatusDto exp1 = status.getExporters().stream()
                .filter(e -> "db1".equals(e.getName())).findFirst().orElseThrow();
        ExporterStatusDto exp2 = status.getExporters().stream()
                .filter(e -> "db2".equals(e.getName())).findFirst().orElseThrow();

        // db1 should have non-empty lastExport (had delta > 0)
        assertFalse(exp1.getLastExport().isEmpty(),
                "db1 should have non-empty lastExport after exporting events");
        // db2 should have empty lastExport (no delta)
        assertEquals("", exp2.getLastExport(),
                "db2 should have empty lastExport since it exported no events");
    }

    @Test
    void formatRelativeTime_ShouldReturnSeconds() {
        Instant recent = Instant.now().minusSeconds(30);
        String result = ExportStatusService.formatRelativeTime(recent);
        assertTrue(result.endsWith("сек назад"), "Expected seconds format, got: " + result);
    }

    @Test
    void formatRelativeTime_ShouldReturnMinutes() {
        Instant fiveMinutesAgo = Instant.now().minus(5, ChronoUnit.MINUTES);
        String result = ExportStatusService.formatRelativeTime(fiveMinutesAgo);
        assertTrue(result.endsWith("мин назад"), "Expected minutes format, got: " + result);
    }

    @Test
    void formatRelativeTime_ShouldReturnHours() {
        Instant twoHoursAgo = Instant.now().minus(2, ChronoUnit.HOURS);
        String result = ExportStatusService.formatRelativeTime(twoHoursAgo);
        assertTrue(result.endsWith("ч назад"), "Expected hours format, got: " + result);
    }

    @Test
    void formatRelativeTime_ShouldReturnDays() {
        Instant threeDaysAgo = Instant.now().minus(3, ChronoUnit.DAYS);
        String result = ExportStatusService.formatRelativeTime(threeDaysAgo);
        assertTrue(result.endsWith("д назад"), "Expected days format, got: " + result);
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

    private static OnecLogProperties createPropertiesWithClickHouse() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getClickhouse().setEnabled(true);
        return properties;
    }
}
