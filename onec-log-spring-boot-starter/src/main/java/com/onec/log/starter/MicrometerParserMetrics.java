package com.onec.log.starter;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.onec.log.model.ObjectType;
import com.onec.log.parser.reader.ParserMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
 *   <li>{@code onec.log.parser.references.missing} - counter of reference lookups the LGF had nothing for
 *       (tags: file, type)</li>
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
    private static final String TAG_TYPE = "type";

    private static final String METRIC_PARSED = "onec.log.parser.events.parsed";
    private static final String METRIC_SKIPPED = "onec.log.parser.events.skipped";
    private static final String METRIC_DURATION = "onec.log.parser.parse.duration";
    private static final String METRIC_LOCK_WAIT = "onec.log.reader.lock.wait";
    private static final String METRIC_PARSE_ERRORS = "onec.log.parser.errors";
    private static final String METRIC_ROTATION_FORCED = "onec.log.reader.rotation.forced";
    private static final String METRIC_DATA_DROPPED = "onec.log.parser.data.dropped";
    private static final String METRIC_REFERENCES_MISSING = "onec.log.parser.references.missing";

    private final MeterRegistry registry;

    private record FileMeters(Counter parsed, Counter skipped, Timer duration, Timer lockWait) {}

    private record CacheGaugeSuppliers(Supplier<Number> hitRate, Supplier<Number> size, Supplier<Number> evictions) {}

    private final Cache<String, FileMeters> fileMetersCache;
    /** Bounded cache of parse-error counters keyed by {@code "file|reason"} to cap meter cardinality. */
    private final Cache<String, Counter> errorCountersCache;
    /** Bounded cache of forced-rotation counters keyed by file name to cap meter cardinality. */
    private final Cache<String, Counter> rotationCountersCache;
    /** Bounded cache of dropped-data counters keyed by file name to cap meter cardinality. */
    private final Cache<String, Counter> droppedCountersCache;
    /** Bounded cache of missing-reference counters keyed by {@code "lgfPath|type"} to cap meter cardinality. */
    private final Cache<String, Counter> missingCountersCache;
    /** Single gauge holder per LGF path so multiple storages/restarts update suppliers without duplicate registration. */
    private final ConcurrentMap<String, AtomicReference<CacheGaugeSuppliers>> cacheGaugeHolders =
            new ConcurrentHashMap<>();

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

        this.errorCountersCache = counterCache(maxFiles, executor, "parser error counter for");
        this.rotationCountersCache = counterCache(maxFiles, executor, "forced-rotation counter for file");
        this.droppedCountersCache = counterCache(maxFiles, executor, "dropped-data counter for file");
        this.missingCountersCache = counterCache(maxFiles, executor, "missing-reference counter for");
    }

    /**
     * A bounded cache of counters: an evicted counter is removed from the registry, so the meter cardinality
     * stays capped.
     *
     * @param evicted what the DEBUG line on eviction calls the counter, before its key
     */
    private Cache<String, Counter> counterCache(int maxFiles, Executor executor, String evicted) {
        var builder = Caffeine.newBuilder()
                .maximumSize(maxFiles)
                .removalListener((String key, Counter counter, RemovalCause cause) -> {
                    if (counter != null) {
                        removeMeter(counter.getId());
                        log.debug("Evicted {}: {} (cause: {})", evicted, key, cause);
                    }
                });
        if (executor != null) {
            builder.executor(executor);
        }
        return builder.build();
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
                        .publishPercentiles(0.5, 0.95, 0.99)
                        .register(registry)
        ));
    }

    @Override
    public void recordEventParsed(String lgpFileName, long durationMs) {
        FileMeters meters = getOrCreateMeters(lgpFileName);
        meters.parsed().increment();
        meters.duration().record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    @Override
    public void recordEventSkipped(String lgpFileName) {
        FileMeters meters = getOrCreateMeters(lgpFileName);
        meters.skipped().increment();
    }

    @Override
    public void recordLockWait(String lgpFileName, long waitMs) {
        FileMeters meters = getOrCreateMeters(lgpFileName);
        meters.lockWait().record(Math.max(0L, waitMs), TimeUnit.MILLISECONDS);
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
    public void recordDataDropped(String fileName, long droppedChars) {
        Counter counter = droppedCountersCache.get(fileName, key ->
                Counter.builder(METRIC_DATA_DROPPED)
                        .description("Log characters discarded without being parsed: a single node "
                                + "outgrew the pending-data limit and its buffer was dropped to "
                                + "prevent OOM")
                        .baseUnit("characters")
                        .tag(TAG_FILE, key)
                        .register(registry));
        counter.increment(droppedChars);
    }

    @Override
    public void recordReferenceMissing(String lgfPath, ObjectType type) {
        String typeTag = type.name().toLowerCase(Locale.ROOT);
        Counter counter = missingCountersCache.get(lgfPath + '|' + typeTag, key ->
                Counter.builder(METRIC_REFERENCES_MISSING)
                        .description("Reference lookups the LGF file had nothing for, even after a full "
                                + "read: the event is written with an empty value for that reference")
                        .tag(TAG_FILE, lgfPath)
                        .tag(TAG_TYPE, typeTag)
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
        var suppliers = new CacheGaugeSuppliers(hitRateSupplier, sizeSupplier, evictionSupplier);
        boolean[] created = {false};
        AtomicReference<CacheGaugeSuppliers> holder = cacheGaugeHolders.compute(lgfPath, (_, existing) -> {
            if (existing == null) {
                created[0] = true;
                return new AtomicReference<>(suppliers);
            }
            existing.set(suppliers);
            return existing;
        });

        if (created[0]) {
            Gauge.builder("onec.log.parser.cache.hit.rate", holder, h -> readNumber(h.get().hitRate()))
                    .description("LGF reference cache hit rate (0.0 to 1.0)")
                    .tag(TAG_LGF_PATH, lgfPath)
                    .register(registry);

            Gauge.builder("onec.log.parser.cache.size", holder, h -> readNumber(h.get().size()))
                    .description("LGF reference cache current size (entries)")
                    .tag(TAG_LGF_PATH, lgfPath)
                    .register(registry);

            Gauge.builder("onec.log.parser.cache.evictions", holder, h -> readNumber(h.get().evictions()))
                    .description("LGF reference cache total eviction count")
                    .tag(TAG_LGF_PATH, lgfPath)
                    .register(registry);
        }
    }

    private static double readNumber(Supplier<Number> supplier) {
        Number value = supplier.get();
        return value != null ? value.doubleValue() : Double.NaN;
    }

    long cacheSize() {
        fileMetersCache.cleanUp();
        return fileMetersCache.estimatedSize();
    }
}
