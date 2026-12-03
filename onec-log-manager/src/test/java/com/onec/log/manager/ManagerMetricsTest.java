package com.onec.log.manager;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class ManagerMetricsTest {

    private SimpleMeterRegistry registry;
    private MutableGaugeSource source;
    private ManagerMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        source = new MutableGaugeSource();
        metrics = new ManagerMetrics(registry, source);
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
    void activeExportersGauge_reflectsSourceValue() {
        Gauge gauge = registry.find("onec.log.manager.exporters.active").gauge();
        assertNotNull(gauge);
        assertEquals(0.0, gauge.value());

        source.active.set(5);
        assertEquals(5.0, gauge.value());

        source.active.set(2);
        assertEquals(2.0, gauge.value());
    }

    @Test
    void admissionWaitingGauge_isRegisteredAndReflectsSourceValue() {
        Gauge gauge = registry.find("onec.log.exporter.admission.waiting").gauge();
        assertNotNull(gauge, "onec.log.exporter.admission.waiting gauge must be registered");
        assertEquals(0.0, gauge.value());

        source.waiting.set(3);
        assertEquals(3.0, gauge.value());
    }

    @Test
    void failingExportersGauge_isRegisteredWithoutTagsAndReflectsSourceValue() {
        Gauge gauge = registry.find("onec.log.manager.exporters.failing").gauge();
        assertNotNull(gauge, "onec.log.manager.exporters.failing gauge must be registered");
        assertTrue(gauge.getId().getTags().isEmpty(),
                "a tag carrying the exporter name or the reason would be unbounded cardinality");
        assertEquals(0.0, gauge.value());

        source.failing.set(2);
        assertEquals(2.0, gauge.value());
    }

    @Test
    void failingReadWatchersGauge_isRegisteredWithoutTagsAndReflectsSourceValue() {
        Gauge gauge = registry.find("onec.log.manager.watchers.read.failed").gauge();
        assertNotNull(gauge, "onec.log.manager.watchers.read.failed gauge must be registered");
        assertTrue(gauge.getId().getTags().isEmpty(),
                "a tag carrying the folder path would be unbounded cardinality and leak FS paths");
        assertEquals(0.0, gauge.value());

        source.failingReadWatchers.set(4);
        assertEquals(4.0, gauge.value());
    }

    @Test
    void gaugesAreBoundToDistinctNamedMethodsWithoutSwapping() {
        source.active.set(11);
        source.waiting.set(22);
        source.failing.set(33);
        source.failingReadWatchers.set(44);

        assertEquals(11.0, registry.find("onec.log.manager.exporters.active").gauge().value());
        assertEquals(22.0, registry.find("onec.log.exporter.admission.waiting").gauge().value());
        assertEquals(33.0, registry.find("onec.log.manager.exporters.failing").gauge().value());
        assertEquals(44.0, registry.find("onec.log.manager.watchers.read.failed").gauge().value());
    }

    @Test
    void constructor_nullRegistryWithSource_throwsNPE() {
        assertThrows(NullPointerException.class,
                () -> new ManagerMetrics(null, source));
    }

    @Test
    void constructor_nullSource_throwsNPEBeforeRegisteringAnything() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();

        assertThrows(NullPointerException.class,
                () -> new ManagerMetrics(reg, (ManagerGaugeSource) null));
        assertTrue(reg.getMeters().isEmpty(),
                "a rejected constructor must not leave half of its meters in the registry");
    }

    /**
     * The deprecated positional overloads must not fake {@code exporters.failing} or
     * {@code watchers.read.failed} with a constant zero: an alert on {@code > 0} would stay silent
     * forever, whereas a missing series is visible to {@code absent()}.
     */
    @Test
    @SuppressWarnings("deprecation")
    void deprecatedOverloads_doNotRegisterUnprovidedAlertGauges() {
        SimpleMeterRegistry twoArg = new SimpleMeterRegistry();
        new ManagerMetrics(twoArg, () -> 0);
        SimpleMeterRegistry threeArg = new SimpleMeterRegistry();
        new ManagerMetrics(threeArg, () -> 0, () -> 0);
        SimpleMeterRegistry fourArg = new SimpleMeterRegistry();
        new ManagerMetrics(fourArg, () -> 0, () -> 0, () -> 0);

        assertNull(twoArg.find("onec.log.manager.exporters.failing").gauge());
        assertNull(twoArg.find("onec.log.manager.watchers.read.failed").gauge());
        assertNull(threeArg.find("onec.log.manager.exporters.failing").gauge());
        assertNull(threeArg.find("onec.log.manager.watchers.read.failed").gauge());
        assertNotNull(fourArg.find("onec.log.manager.exporters.failing").gauge());
        assertNull(fourArg.find("onec.log.manager.watchers.read.failed").gauge());
    }

    @Test
    @SuppressWarnings("deprecation")
    void deprecatedConstructor_nullFailingSupplier_throwsNPEBeforeRegisteringAnything() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();

        assertThrows(NullPointerException.class,
                () -> new ManagerMetrics(reg, () -> 0, () -> 0, null));
        assertTrue(reg.getMeters().isEmpty(),
                "a rejected constructor must not leave half of its meters in the registry");
    }

    @Test
    @SuppressWarnings("deprecation")
    void deprecatedConstructor_nullWatchersSupplier_throwsNPEBeforeRegisteringAnything() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();

        assertThrows(NullPointerException.class,
                () -> new ManagerMetrics(reg, () -> 0, () -> 0, () -> 0, null));
        assertTrue(reg.getMeters().isEmpty(),
                "a rejected constructor must not leave half of its meters in the registry");
    }

    @Test
    void recordConfigReload_incrementsCounter() {
        metrics.recordConfigReload();

        Counter counter = registry.find("onec.log.manager.config.reloads").counter();
        assertNotNull(counter);
        assertEquals(1.0, counter.count());
    }

    @Test
    @SuppressWarnings("deprecation")
    void deprecatedConstructor_nullRegistry_throwsNPE() {
        assertThrows(NullPointerException.class,
                () -> new ManagerMetrics(null, () -> 0));
    }

    @Test
    @SuppressWarnings("deprecation")
    void deprecatedConstructor_nullGaugeSupplier_throwsNPE() {
        assertThrows(NullPointerException.class,
                () -> new ManagerMetrics(registry, (Supplier<Number>) null));
    }

    private static final class MutableGaugeSource implements ManagerGaugeSource {
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger waiting = new AtomicInteger();
        final AtomicInteger failing = new AtomicInteger();
        final AtomicInteger failingReadWatchers = new AtomicInteger();

        @Override
        public int activeExporters() {
            return active.get();
        }

        @Override
        public int admissionWaiting() {
            return waiting.get();
        }

        @Override
        public int failingExporters() {
            return failing.get();
        }

        @Override
        public int failingReadWatchers() {
            return failingReadWatchers.get();
        }
    }
}
