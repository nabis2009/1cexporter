package com.onec.log.exporter.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("ExportMetrics — cardinality guard")
class ExportMetricsCardinalityTest {

    @Test
    @DisplayName("Лимит можно настроить через конструктор")
    void configurableLimit() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry, 2);

        metrics.recordQueueBlocked("db1");
        metrics.recordQueueBlocked("db2");
        metrics.recordQueueBlocked("db3"); // попадает в _overflow

        assertEquals(1.0, registry.find("onec.log.queue.blocked")
                .tag("exporter", "db1").counter().count());
        assertEquals(1.0, registry.find("onec.log.queue.blocked")
                .tag("exporter", "db2").counter().count());
        assertEquals(1.0, registry.find("onec.log.queue.blocked")
                .tag("exporter", "_overflow").counter().count());
    }

    @Test
    @DisplayName("Default лимит = 50")
    void defaultLimitIs50() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        for (int i = 0; i < 51; i++) {
            metrics.recordQueueBlocked("db" + i);
        }
        assertNotNull(registry.find("onec.log.queue.blocked")
                .tag("exporter", "db0").counter());
        assertNotNull(registry.find("onec.log.queue.blocked")
                .tag("exporter", "db49").counter());
        assertNotNull(registry.find("onec.log.queue.blocked")
                .tag("exporter", "_overflow").counter());
    }

    @Test
    @DisplayName("Gauge onec.log.metrics.tracked.exporters отражает число tracked names")
    void trackedGauge() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry, 10);

        metrics.recordQueueBlocked("db1");
        metrics.recordQueueBlocked("db2");
        metrics.recordQueueBlocked("db1"); // existing — не увеличивает

        Gauge gauge = registry.find("onec.log.metrics.tracked.exporters").gauge();
        assertNotNull(gauge);
        assertEquals(2.0, gauge.value());
    }

    @Test
    @DisplayName("Некорректный лимит (<=0) приводит к IllegalArgumentException")
    void invalidLimit() {
        MeterRegistry registry = new SimpleMeterRegistry();
        assertThrows(IllegalArgumentException.class, () -> new ExportMetrics(registry, 0));
        assertThrows(IllegalArgumentException.class, () -> new ExportMetrics(registry, -1));
    }
}
