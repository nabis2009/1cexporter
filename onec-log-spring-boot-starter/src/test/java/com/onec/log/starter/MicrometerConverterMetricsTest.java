package com.onec.log.starter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MicrometerConverterMetricsTest {

    private MeterRegistry registry;
    private MicrometerConverterMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerConverterMetrics(registry);
    }

    @Test
    void constructorShouldRejectNullRegistry() {
        assertThatThrownBy(() -> new MicrometerConverterMetrics(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void recordConversionDurationShouldRecordDuration() {
        metrics.recordConversionDuration("test.lgp", 150);
        metrics.recordConversionDuration("test.lgp", 200);

        Timer timer = registry.find("onec.log.converter.duration")
                .tag("file", "test.lgp")
                .timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(2);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(350.0);
    }

    @Test
    void recordReferenceTimeoutShouldIncrementCounter() {
        metrics.recordReferenceTimeout("test.lgp");
        metrics.recordReferenceTimeout("test.lgp");

        Counter counter = registry.find("onec.log.converter.reference.timeout")
                .tag("file", "test.lgp")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(2.0);
    }

    @Test
    void recordConversionFailureShouldIncrementCounter() {
        metrics.recordConversionFailure("test.lgp");

        Counter counter = registry.find("onec.log.converter.failures")
                .tag("file", "test.lgp")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0);
    }

    @Test
    void differentFilesShouldHaveSeparateMeters() {
        metrics.recordConversionDuration("file1.lgp", 10);
        metrics.recordConversionDuration("file2.lgp", 20);

        Timer timer1 = registry.find("onec.log.converter.duration")
                .tag("file", "file1.lgp")
                .timer();
        Timer timer2 = registry.find("onec.log.converter.duration")
                .tag("file", "file2.lgp")
                .timer();

        assertThat(timer1).isNotNull();
        assertThat(timer2).isNotNull();
        assertThat(timer1.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(10.0);
        assertThat(timer2.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(20.0);
    }

    @Test
    void cacheShouldBoundMetersCardinality() {
        int maxFiles = 5;
        var bounded = new MicrometerConverterMetrics(registry, maxFiles, Runnable::run);

        for (int i = 0; i < maxFiles + 3; i++) {
            bounded.recordConversionDuration("file-" + i + ".lgp", 10);
        }

        assertThat(bounded.cacheSize()).isLessThanOrEqualTo(maxFiles);
    }

    @Test
    void evictedMetersShouldBeRemovedFromRegistry() {
        int maxFiles = 3;
        var bounded = new MicrometerConverterMetrics(registry, maxFiles, Runnable::run);

        for (int i = 0; i < maxFiles; i++) {
            bounded.recordConversionDuration("keep-" + i + ".lgp", 10);
            bounded.recordReferenceTimeout("keep-" + i + ".lgp");
            bounded.recordConversionFailure("keep-" + i + ".lgp");
        }

        assertThat(bounded.cacheSize()).isEqualTo(maxFiles);

        for (int i = 0; i < maxFiles + 2; i++) {
            bounded.recordConversionDuration("new-" + i + ".lgp", 10);
        }

        assertThat(bounded.cacheSize()).isLessThanOrEqualTo(maxFiles);

        long durationTimersInRegistry = registry.getMeters().stream()
                .filter(m -> "onec.log.converter.duration".equals(m.getId().getName()))
                .count();
        assertThat(durationTimersInRegistry)
                .as("Duration timers in registry should not exceed maxFiles (%d)", maxFiles)
                .isLessThanOrEqualTo(maxFiles);
    }
}
