package com.onec.log.starter;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.onec.log.parser.reader.ParserMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Micrometer-backed implementation of {@link ParserMetrics}.
 *
 * <p>Registers the following meters:
 * <ul>
 *   <li>{@code onec.log.parser.events.parsed} - counter of successfully parsed events (tag: file)</li>
 *   <li>{@code onec.log.parser.events.skipped} - counter of skipped events (tag: file)</li>
 *   <li>{@code onec.log.parser.parse.duration} - timer for per-event parse duration (tag: file)</li>
 *   <li>{@code onec.log.reader.rotation.forced} - counter of rotations forced by the drain deadline (tag: file)</li>
 *   <li>{@code onec.log.parser.cache.hit.rate} - gauge for LGF cache hit rate (tag: lgf_path)</li>
 *   <li>{@code onec.log.parser.cache.size} - gauge for LGF cache size (tag: lgf_path)</li>
 *   <li>{@code onec.log.parser.cache.evictions} - gauge for LGF cache eviction count (tag: lgf_path)</li>
 * </ul>
 *
 * <p>Per-file meters (parsed, skipped, duration) are bounded by a Caffeine cache with
 * a maximum size of {@value #DEFAULT_MAX_FILES} entries. When an entry is evicted, the
 * corresponding meters are removed from the {@link MeterRegistry} to prevent unbounded
 * cardinality growth during LGP file rotation.
 */
class MicrometerParserMetrics implements ParserMetrics {

    private static final Logger log = LoggerFactory.getLogger(MicrometerParserMetrics.class);

    static final int DEFAULT_MAX_FILES = 1000;

    private static final String TAG_FILE = "file";
    private static final String TAG_LGF_PATH = "lgf_path";
    private static final String TAG_REASON = "reason";

    private static final String METRIC_PARSED = "onec.log.parser.events.parsed";
    private static final String METRIC_SKIPPED = "onec.log.parser.events.skipped";
    private static final String METRIC_DURATION = "onec.log.parser.parse.duration";
    private static final String METRIC_LOCK_WAIT = "onec.log.reader.lock.wait";
    private static final String METRIC_PARSE_ERRORS = "onec.log.parser.errors";
    private static final String METRIC_ROTATION_FORCED = "onec.log.reader.rotation.forced";

    private final MeterRegistry registry;

    private record FileMeters(Counter parsed, Counter skipped, Timer duration, Timer lockWait) {}

    private final Cache<String, FileMeters> fileMetersCache;
    /** Bounded cache of parse-error counters keyed by {@code "file|reason"} to cap meter cardinality. */
    private final Cache<String, Counter> errorCountersCache;
    /** Bounded cache of forced-rotation counters keyed by file name to cap meter cardinality. */
    private final Cache<String, Counter> rotationCountersCache;

    MicrometerParserMetrics(MeterRegistry registry) {
        this(registry, DEFAULT_MAX_FILES);
    }

    MicrometerParserMetrics(MeterRegistry registry, int maxFiles) {
        this(registry, maxFiles, null);
    }

    MicrometerParserMetrics(MeterRegistry registry, int maxFiles, Executor executor) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        var builder = Caffeine.newBuilder()
                .maximumSize(maxFiles)
                .removalListener((String key, FileMeters meters, RemovalCause cause) -> {
                    if (meters != null) {
                        removeMeter(meters.parsed().getId());
                        removeMeter(meters.skipped().getId());
                        removeMeter(meters.duration().getId());
                        removeMeter(meters.lockWait().getId());
                        log.debug("Evicted parser meters for file: {} (cause: {})", key, cause);
                    }
                });
        if (executor != null) {
            builder.executor(executor);
        }
        this.fileMetersCache = builder.build();

        var errorBuilder = Caffeine.newBuilder()
                .maximumSize(maxFiles)
                .removalListener((String key, Counter counter, RemovalCause cause) -> {
                    if (counter != null) {
                        removeMeter(counter.getId());
                        log.debug("Evicted parser error counter for: {} (cause: {})", key, cause);
                    }
                });
        if (executor != null) {
            errorBuilder.executor(executor);
        }
        this.errorCountersCache = errorBuilder.build();

        var rotationBuilder = Caffeine.newBuilder()
                .maximumSize(maxFiles)
                .removalListener((String key, Counter counter, RemovalCause cause) -> {
                    if (counter != null) {
                        removeMeter(counter.getId());
                        log.debug("Evicted forced-rotation counter for file: {} (cause: {})", key, cause);
                    }
                });
        if (executor != null) {
            rotationBuilder.executor(executor);
        }
        this.rotationCountersCache = rotationBuilder.build();
    }

    private void removeMeter(Meter.Id meterId) {
        registry.remove(meterId);
    }

    private FileMeters getOrCreateMeters(String lgpFileName) {
        return fileMetersCache.get(lgpFileName, f -> new FileMeters(
                Counter.builder(METRIC_PARSED)
                        .description("Total events successfully parsed from LGP files")
                        .tag(TAG_FILE, f)
                        .register(registry),
                Counter.builder(METRIC_SKIPPED)
                        .description("Total events skipped during parsing (filtered by date, etc.)")
                        .tag(TAG_FILE, f)
                        .register(registry),
                Timer.builder(METRIC_DURATION)
                        .description("Per-event parse and conversion duration")
                        .tag(TAG_FILE, f)
                        .register(registry),
                Timer.builder(METRIC_LOCK_WAIT)
                        .description("Time spent waiting for LGP reader lock")
                        .tag(TAG_FILE, f)
                        .register(registry)
        ));
    }

    @Override
    public void recordEventParsed(String lgpFileName, long durationMs) {
        FileMeters meters = getOrCreateMeters(lgpFileName);
        meters.parsed().increment();
        meters.duration().record(durationMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void recordEventSkipped(String lgpFileName) {
        FileMeters meters = getOrCreateMeters(lgpFileName);
        meters.skipped().increment();
    }

    @Override
    public void recordLockWait(String lgpFileName, long waitMs) {
        FileMeters meters = getOrCreateMeters(lgpFileName);
        meters.lockWait().record(waitMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void recordParseError(String fileName, String reason) {
        String safeReason = reason != null ? reason : "unknown";
        Counter counter = errorCountersCache.get(fileName + '|' + safeReason, key ->
                Counter.builder(METRIC_PARSE_ERRORS)
                        .description("Total parse errors (LogParseException) while reading LGP/LGF files")
                        .tag(TAG_FILE, fileName)
                        .tag(TAG_REASON, safeReason)
                        .register(registry));
        counter.increment();
    }

    @Override
    public void recordRotationForced(String lgpFileName) {
        Counter counter = rotationCountersCache.get(lgpFileName, key ->
                Counter.builder(METRIC_ROTATION_FORCED)
                        .description("Rotations forced by the drain deadline: the old .lgp was still "
                                + "being written when the switch happened, tail events are lost")
                        .tag(TAG_FILE, key)
                        .register(registry));
        counter.increment();
    }

    @Override
    public void registerCacheGauges(String lgfPath,
                                    Supplier<Number> hitRateSupplier,
                                    Supplier<Number> sizeSupplier,
                                    Supplier<Number> evictionSupplier) {
        Gauge.builder("onec.log.parser.cache.hit.rate", hitRateSupplier)
                .description("LGF reference cache hit rate (0.0 to 1.0)")
                .tag(TAG_LGF_PATH, lgfPath)
                .register(registry);

        Gauge.builder("onec.log.parser.cache.size", sizeSupplier)
                .description("LGF reference cache current size (entries)")
                .tag(TAG_LGF_PATH, lgfPath)
                .register(registry);

        Gauge.builder("onec.log.parser.cache.evictions", evictionSupplier)
                .description("LGF reference cache total eviction count")
                .tag(TAG_LGF_PATH, lgfPath)
                .register(registry);
    }

    long cacheSize() {
        fileMetersCache.cleanUp();
        return fileMetersCache.estimatedSize();
    }
}
