package com.onec.log.starter;

import com.onec.log.model.ObjectType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MicrometerParserMetricsTest {

    private MeterRegistry registry;
    private MicrometerParserMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerParserMetrics(registry);
    }

    @Test
    void constructorShouldRejectNullRegistry() {
        assertThatThrownBy(() -> new MicrometerParserMetrics(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void recordEventParsedShouldIncrementCounter() {
        metrics.recordEventParsed("test.lgp", 10);
        metrics.recordEventParsed("test.lgp", 20);

        Counter counter = registry.find("onec.log.parser.events.parsed")
                .tag("file", "test.lgp")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(2.0);
    }

    @Test
    void recordEventParsedShouldRecordDuration() {
        metrics.recordEventParsed("test.lgp", 150);

        Timer timer = registry.find("onec.log.parser.parse.duration")
                .tag("file", "test.lgp")
                .timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(150.0);
    }

    @Test
    void recordEventSkippedShouldIncrementCounter() {
        metrics.recordEventSkipped("test.lgp");
        metrics.recordEventSkipped("test.lgp");
        metrics.recordEventSkipped("test.lgp");

        Counter counter = registry.find("onec.log.parser.events.skipped")
                .tag("file", "test.lgp")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(3.0);
    }

    @Test
    void recordParseErrorShouldIncrementCounterTaggedByFileAndReason() {
        metrics.recordParseError("20250101.lgp", "read");
        metrics.recordParseError("20250101.lgp", "read");
        metrics.recordParseError("20250101.lgp", "io");

        Counter readErrors = registry.find("onec.log.parser.errors")
                .tag("file", "20250101.lgp").tag("reason", "read").counter();
        assertThat(readErrors).isNotNull();
        assertThat(readErrors.count()).isEqualTo(2.0);

        Counter ioErrors = registry.find("onec.log.parser.errors")
                .tag("file", "20250101.lgp").tag("reason", "io").counter();
        assertThat(ioErrors).isNotNull();
        assertThat(ioErrors.count()).isEqualTo(1.0);
    }

    @Test
    void recordRotationForcedShouldIncrementCounterTaggedByFile() {
        metrics.recordRotationForced("20250101120000.lgp");
        metrics.recordRotationForced("20250101120000.lgp");

        Counter counter = registry.find("onec.log.reader.rotation.forced")
                .tag("file", "20250101120000.lgp")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(2.0);
    }

    @Test
    void recordReferenceMissingShouldIncrementCounterTaggedByFileAndType() {
        String lgf = "/var/1c/srvinfo/reg_1541/uuid/1Cv8Log/1Cv8.lgf";
        metrics.recordReferenceMissing(lgf, ObjectType.METADATA);
        metrics.recordReferenceMissing(lgf, ObjectType.METADATA);
        metrics.recordReferenceMissing(lgf, ObjectType.MAIN_PORTS);

        Counter metadata = registry.find("onec.log.parser.references.missing")
                .tag("file", lgf).tag("type", "metadata").counter();
        assertThat(metadata).isNotNull();
        assertThat(metadata.count()).isEqualTo(2.0);

        Counter mainPorts = registry.find("onec.log.parser.references.missing")
                .tag("file", lgf).tag("type", "main_ports").counter();
        assertThat(mainPorts).isNotNull();
        assertThat(mainPorts.count()).isEqualTo(1.0);
    }

    @Test
    void differentFilesShouldHaveSeparateCounters() {
        metrics.recordEventParsed("file1.lgp", 10);
        metrics.recordEventParsed("file2.lgp", 20);

        Counter counter1 = registry.find("onec.log.parser.events.parsed")
                .tag("file", "file1.lgp")
                .counter();
        Counter counter2 = registry.find("onec.log.parser.events.parsed")
                .tag("file", "file2.lgp")
                .counter();

        assertThat(counter1).isNotNull();
        assertThat(counter2).isNotNull();
        assertThat(counter1.count()).isEqualTo(1.0);
        assertThat(counter2.count()).isEqualTo(1.0);
    }

    @Test
    void registerCacheGaugesShouldCreateAllGauges() {
        var hitRate = new AtomicInteger(75);
        var size = new AtomicInteger(1000);
        var evictions = new AtomicInteger(42);

        metrics.registerCacheGauges(
                "/path/to/1Cv8.lgf",
                () -> hitRate.get() / 100.0,
                size::get,
                evictions::get
        );

        Gauge hitRateGauge = registry.find("onec.log.parser.cache.hit.rate")
                .tag("lgf_path", "/path/to/1Cv8.lgf")
                .gauge();
        assertThat(hitRateGauge).isNotNull();
        assertThat(hitRateGauge.value()).isEqualTo(0.75);

        Gauge sizeGauge = registry.find("onec.log.parser.cache.size")
                .tag("lgf_path", "/path/to/1Cv8.lgf")
                .gauge();
        assertThat(sizeGauge).isNotNull();
        assertThat(sizeGauge.value()).isEqualTo(1000.0);

        Gauge evictionsGauge = registry.find("onec.log.parser.cache.evictions")
                .tag("lgf_path", "/path/to/1Cv8.lgf")
                .gauge();
        assertThat(evictionsGauge).isNotNull();
        assertThat(evictionsGauge.value()).isEqualTo(42.0);
    }

    @Test
    void cacheGaugesShouldReflectUpdatedValues() {
        var size = new AtomicInteger(100);

        metrics.registerCacheGauges(
                "/lgf/path",
                () -> 0.5,
                size::get,
                () -> 0
        );

        Gauge sizeGauge = registry.find("onec.log.parser.cache.size")
                .tag("lgf_path", "/lgf/path")
                .gauge();
        assertThat(sizeGauge).isNotNull();
        assertThat(sizeGauge.value()).isEqualTo(100.0);

        size.set(500);
        assertThat(sizeGauge.value()).isEqualTo(500.0);
    }

    @Test
    void registerCacheGaugesForSamePathUpdatesSuppliersWithoutDuplicateRegistration() {
        metrics.registerCacheGauges("/shared/1Cv8.lgf", () -> 0.25, () -> 10, () -> 1);
        metrics.registerCacheGauges("/shared/1Cv8.lgf", () -> 0.90, () -> 250, () -> 5);

        assertThat(registry.find("onec.log.parser.cache.hit.rate").tag("lgf_path", "/shared/1Cv8.lgf").gauges())
                .hasSize(1);
        assertThat(registry.find("onec.log.parser.cache.hit.rate").tag("lgf_path", "/shared/1Cv8.lgf").gauge().value())
                .isEqualTo(0.90);
        assertThat(registry.find("onec.log.parser.cache.size").tag("lgf_path", "/shared/1Cv8.lgf").gauge().value())
                .isEqualTo(250.0);
        assertThat(registry.find("onec.log.parser.cache.evictions").tag("lgf_path", "/shared/1Cv8.lgf").gauge().value())
                .isEqualTo(5.0);
    }

    @Test
    void cacheShouldBoundMetersCardinality() {
        int maxFiles = 5;
        var bounded = new MicrometerParserMetrics(registry, maxFiles, Runnable::run);

        for (int i = 0; i < maxFiles + 3; i++) {
            bounded.recordEventParsed("file-" + i + ".lgp", 10);
        }

        assertThat(bounded.cacheSize()).isLessThanOrEqualTo(maxFiles);
    }

    @Test
    void evictedMetersShouldBeRemovedFromRegistry() {
        int maxFiles = 3;
        var bounded = new MicrometerParserMetrics(registry, maxFiles, Runnable::run);

        for (int i = 0; i < maxFiles; i++) {
            bounded.recordEventParsed("keep-" + i + ".lgp", 10);
            bounded.recordEventSkipped("keep-" + i + ".lgp");
        }

        assertThat(bounded.cacheSize()).isEqualTo(maxFiles);

        long metersBefore = registry.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith("onec.log.parser."))
                .count();

        for (int i = 0; i < maxFiles + 2; i++) {
            bounded.recordEventParsed("new-" + i + ".lgp", 10);
        }

        long metersAfter = registry.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith("onec.log.parser."))
                .count();

        assertThat(metersAfter).isLessThanOrEqualTo(metersBefore + (maxFiles + 2) * 3L);
        assertThat(bounded.cacheSize()).isLessThanOrEqualTo(maxFiles);

        long parsedCountersInRegistry = registry.getMeters().stream()
                .filter(m -> "onec.log.parser.events.parsed".equals(m.getId().getName()))
                .count();
        assertThat(parsedCountersInRegistry)
                .as("Parsed counters in registry should not exceed maxFiles (%d)", maxFiles)
                .isLessThanOrEqualTo(maxFiles);

        int totalFiles = maxFiles + (maxFiles + 2);
        long evictedFileCount = totalFiles - bounded.cacheSize();
        assertThat(evictedFileCount)
                .as("Some files must have been evicted from the cache")
                .isGreaterThan(0);

        int removedMeterSets = 0;
        for (int i = 0; i < maxFiles; i++) {
            String file = "keep-" + i + ".lgp";
            if (registry.find("onec.log.parser.events.parsed").tag("file", file).counter() == null) {
                removedMeterSets++;
            }
        }
        for (int i = 0; i < maxFiles + 2; i++) {
            String file = "new-" + i + ".lgp";
            if (registry.find("onec.log.parser.events.parsed").tag("file", file).counter() == null) {
                removedMeterSets++;
            }
        }
        assertThat(removedMeterSets)
                .as("At least %d file meter sets should have been removed from registry", evictedFileCount)
                .isGreaterThanOrEqualTo((int) evictedFileCount);
    }

    @Test
    void recordLockWaitShouldRecordDuration() {
        metrics.recordLockWait("test.lgp", 5);
        metrics.recordLockWait("test.lgp", 10);

        Timer timer = registry.find("onec.log.reader.lock.wait")
                .tag("file", "test.lgp")
                .timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(2);
        assertThat(timer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(15.0);
    }

    @Test
    void reAccessedFileShouldNotBeEvicted() {
        int maxFiles = 3;
        var bounded = new MicrometerParserMetrics(registry, maxFiles);

        bounded.recordEventParsed("hot-file.lgp", 10);

        for (int i = 0; i < maxFiles + 2; i++) {
            bounded.recordEventParsed("hot-file.lgp", 5);
            bounded.recordEventParsed("cold-" + i + ".lgp", 10);
        }

        Counter hotCounter = registry.find("onec.log.parser.events.parsed")
                .tag("file", "hot-file.lgp")
                .counter();
        assertThat(hotCounter).isNotNull();
        assertThat(hotCounter.count()).isGreaterThan(1.0);
    }
}
