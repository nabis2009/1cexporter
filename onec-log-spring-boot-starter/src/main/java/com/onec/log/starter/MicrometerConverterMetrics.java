package com.onec.log.starter;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.onec.log.converter.ConverterMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Micrometer-backed implementation of {@link ConverterMetrics}.
 *
 * <p>Registers the following meters:
 * <ul>
 *   <li>{@code onec.log.converter.duration} - timer for per-event conversion duration (tag: file)</li>
 *   <li>{@code onec.log.converter.reference.timeout} - counter of reference resolution timeouts (tag: file)</li>
 *   <li>{@code onec.log.converter.failures} - counter of failed conversions (tag: file)</li>
 * </ul>
 *
 * <p>Per-file meters are bounded by a Caffeine cache with a maximum size of
 * {@value #DEFAULT_MAX_FILES} entries. When an entry is evicted, the corresponding
 * meters are removed from the {@link MeterRegistry} to prevent unbounded cardinality growth.
 */
class MicrometerConverterMetrics implements ConverterMetrics {

    private static final Logger log = LoggerFactory.getLogger(MicrometerConverterMetrics.class);

    static final int DEFAULT_MAX_FILES = 1000;

    private static final String TAG_FILE = "file";

    private static final String METRIC_DURATION = "onec.log.converter.duration";
    private static final String METRIC_TIMEOUT = "onec.log.converter.reference.timeout";
    private static final String METRIC_FAILURES = "onec.log.converter.failures";
    private static final String METRIC_POISON = "onec.log.converter.poison.skipped";

    private final MeterRegistry registry;

    private record FileMeters(Timer duration, Counter timeout, Counter failures, Counter poison) {}

    private final Cache<String, FileMeters> fileMetersCache;

    MicrometerConverterMetrics(MeterRegistry registry) {
        this(registry, DEFAULT_MAX_FILES, null);
    }

    MicrometerConverterMetrics(MeterRegistry registry, int maxFiles, Executor executor) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        var builder = Caffeine.newBuilder()
                .maximumSize(maxFiles)
                .removalListener((String key, FileMeters meters, RemovalCause cause) -> {
                    if (meters != null) {
                        removeMeter(meters.duration().getId());
                        removeMeter(meters.timeout().getId());
                        removeMeter(meters.failures().getId());
                        removeMeter(meters.poison().getId());
                        log.debug("Evicted converter meters for file: {} (cause: {})", key, cause);
                    }
                });
        if (executor != null) {
            builder.executor(executor);
        }
        this.fileMetersCache = builder.build();
    }

    private void removeMeter(Meter.Id meterId) {
        registry.remove(meterId);
    }

    private FileMeters getOrCreateMeters(String fileName) {
        return fileMetersCache.get(fileName, f -> new FileMeters(
                Timer.builder(METRIC_DURATION)
                        .description("Per-event AST to EventLogItem conversion duration")
                        .tag(TAG_FILE, f)
                        .register(registry),
                Counter.builder(METRIC_TIMEOUT)
                        .description("Reference resolution timeouts during conversion")
                        .tag(TAG_FILE, f)
                        .register(registry),
                Counter.builder(METRIC_FAILURES)
                        .description("Failed event conversions")
                        .tag(TAG_FILE, f)
                        .register(registry),
                Counter.builder(METRIC_POISON)
                        .description("Poison events skipped after repeated reference resolution timeouts")
                        .tag(TAG_FILE, f)
                        .register(registry)
        ));
    }

    @Override
    public void recordConversionDuration(String fileName, long durationMs) {
        FileMeters meters = getOrCreateMeters(fileName);
        meters.duration().record(durationMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void recordReferenceTimeout(String fileName) {
        FileMeters meters = getOrCreateMeters(fileName);
        meters.timeout().increment();
    }

    @Override
    public void recordConversionFailure(String fileName) {
        FileMeters meters = getOrCreateMeters(fileName);
        meters.failures().increment();
    }

    @Override
    public void recordPoisonSkipped(String fileName) {
        FileMeters meters = getOrCreateMeters(fileName);
        meters.poison().increment();
    }

    long cacheSize() {
        fileMetersCache.cleanUp();
        return fileMetersCache.estimatedSize();
    }
}
