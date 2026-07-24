package com.onec.log.manager;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ManagerMetricsTest {

    private SimpleMeterRegistry registry;
    private AtomicInteger activeCount;
    private ManagerMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        activeCount = new AtomicInteger(0);
        metrics = new ManagerMetrics(registry, activeCount::get);
    }

    @Test
    void recordExporterStarted_incrementsCounter() {
        metrics.recordExporterStarted();
        metrics.recordExporterStarted();

        Counter counter = registry.find("onec.log.manager.exporters.started").counter();
        assertNotNull(counter);
        assertEquals(2.0, counter.count());
    }

    @Test
    void recordExporterStopped_incrementsCounter() {
        metrics.recordExporterStopped();

        Counter counter = registry.find("onec.log.manager.exporters.stopped").counter();
        assertNotNull(counter);
        assertEquals(1.0, counter.count());
    }

    @Test
    void recordExporterError_incrementsCounter() {
        metrics.recordExporterError();
        metrics.recordExporterError();
        metrics.recordExporterError();

        Counter counter = registry.find("onec.log.manager.exporters.errors").counter();
        assertNotNull(counter);
        assertEquals(3.0, counter.count());
    }

    @Test
    void activeExportersGauge_reflectsSupplierValue() {
        Gauge gauge = registry.find("onec.log.manager.exporters.active").gauge();
        assertNotNull(gauge);
        assertEquals(0.0, gauge.value());

        activeCount.set(5);
        assertEquals(5.0, gauge.value());

        activeCount.set(2);
        assertEquals(2.0, gauge.value());
    }

    @Test
    void admissionWaitingGauge_isRegisteredAndReflectsSupplierValue() {
        AtomicInteger waiting = new AtomicInteger(0);
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        new ManagerMetrics(reg, () -> 0, waiting::get);

        Gauge gauge = reg.find("onec.log.exporter.admission.waiting").gauge();
        assertNotNull(gauge, "onec.log.exporter.admission.waiting gauge must be registered");
        assertEquals(0.0, gauge.value());

        waiting.set(3);
        assertEquals(3.0, gauge.value());
    }

    @Test
    void recordConfigReload_incrementsCounter() {
        metrics.recordConfigReload();

        Counter counter = registry.find("onec.log.manager.config.reloads").counter();
        assertNotNull(counter);
        assertEquals(1.0, counter.count());
    }

    @Test
    void constructor_nullRegistry_throwsNPE() {
        assertThrows(NullPointerException.class,
                () -> new ManagerMetrics(null, () -> 0));
    }

    @Test
    void constructor_nullGaugeSupplier_throwsNPE() {
        assertThrows(NullPointerException.class,
                () -> new ManagerMetrics(registry, null));
    }
}
