package com.onec.log.exporter.metrics;

import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerMeters;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;

import org.jetbrains.annotations.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class ExportMetrics {

    private static final Logger logger = LoggerFactory.getLogger(ExportMetrics.class);

    /** Default cardinality limit when none is supplied through the constructor. */
    public static final int DEFAULT_MAX_TRACKED_EXPORTERS = 50;
    private static final String OVERFLOW_EXPORTER = "_overflow";
    private static final String TAG_DESTINATION = "destination";
    private static final String TAG_EXPORTER = "exporter";
    private static final String TAG_QUALIFIER = "qualifier";
    private static final String NO_QUALIFIER = "_none";
    private static final String UNKNOWN_EXPORTER = "_unknown";
    private static final String TAG_SOURCE = "source";
    private static final String TAG_REASON = "reason";

    /** {@code reason} for events dropped from the queue while the pipeline was shutting down. */
    public static final String DISCARD_REASON_SHUTDOWN = "shutdown";
    /** {@code reason} for events the producer could not enqueue because the queue was full on cancel. */
    public static final String DISCARD_REASON_QUEUE_FULL_ON_CANCEL = "queue_full_on_cancel";
    /**
     * {@code reason} for a batch whose write has no known outcome when the session ends: on shutdown,
     * while the write was in flight — the forced-shutdown deadline expired, or an interrupt ended the
     * wait — or when the writing broke on it and the session failed: an {@code Error} the write
     * reported, a failure escaping the retry layer, a writer thread interrupted outside shutdown
     * (ADR-0013).
     */
    public static final String DISCARD_REASON_IN_FLIGHT = "in_flight";
    /**
     * {@code reason} for a batch neither the storage nor the spill buffer took, which the cursor did
     * not reach before the session ended.
     */
    public static final String DISCARD_REASON_CURSOR_HELD = "cursor_held";

    private static final Set<String> DISCARD_REASONS = Set.of(DISCARD_REASON_SHUTDOWN,
            DISCARD_REASON_QUEUE_FULL_ON_CANCEL, DISCARD_REASON_IN_FLIGHT, DISCARD_REASON_CURSOR_HELD);

    private final AtomicBoolean cardinalityWarned = new AtomicBoolean(false);
    private final Set<String> trackedExporters = ConcurrentHashMap.newKeySet();
    private final int maxTrackedExporters;

    private final MeterRegistry registry;
    // Keyed by (destination, exporter, qualifier) — see ExporterMeterKey. The exporter name alone
    // is not an identity: two exporters of one information base into different storages are a
    // supported configuration since 2.5, and keying on the name collapsed them onto one meter.
    private final ConcurrentMap<ExporterMeterKey, Counter> counters = new ConcurrentHashMap<>();
    private final ConcurrentMap<ExporterMeterKey, Timer> timers = new ConcurrentHashMap<>();
    private final ConcurrentMap<ExporterMeterKey, Counter> lostCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<DiscardKey, Counter> discardedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> readCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Timer> readTimers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> queryCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Timer> queryTimers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> queryErrorCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> cursorFailureCounters = new ConcurrentHashMap<>();
    // Deliberately NOT events.lost: that counter is owned by EventLogExporter alone, and the boundary
    // is enforced by LostAccountingOwnershipTest. This one describes something only the storage can
    // observe — how a batch had to be routed — while the eventual outcome of the events stays with
    // the exporter.
    private final ConcurrentMap<String, Counter> bulkUnattributedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> rejectedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> indexFallbackCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spilledCounters = new ConcurrentHashMap<>();
    // Distinct meter family from spilledCounters (which is keyed by destination alone), kept in a
    // separate map to avoid accidental cross-removal in unregisterExporter().
    private final ConcurrentMap<ExporterMeterKey, Counter> spilledExportCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillReplayedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillDroppedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillBufferFullCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillSizeUnconfirmedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillDrainTimeoutCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillEvictedTtlCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillEvictedSizeCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Timer> spillReplayTimers = new ConcurrentHashMap<>();
    private final ConcurrentMap<ExporterStorageKey, List<Gauge>> spillGauges = new ConcurrentHashMap<>();
    // Keyed like the spill gauges, {destination, exporter, qualifier}: a quarantine and a failing replay
    // belong to one buffer, and a series shared by namesakes could not say whose (#112).
    private final ConcurrentMap<ExporterStorageKey, Counter> spillReplayFailureCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<ExporterStorageKey, Counter> spillQuarantinedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<ExporterStorageKey, Gauge> cursorPendingGauges = new ConcurrentHashMap<>();
    // Keyed like the spill gauges: a storage's circuit breaker belongs to one exporter, and the breaker
    // name alone is the backend type, shared by every storage of it (#115). Outlives the sessions that
    // bind to it, so its counters run on across them — see bindCircuitBreaker.
    private final ConcurrentMap<ExporterStorageKey, BreakerSlot> circuitBreakers = new ConcurrentHashMap<>();
    // Tag set is {exporter} only, so the key carries a null destination — see ExporterMeterKey.
    private final ConcurrentMap<ExporterMeterKey, Counter> queueBlockedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<ExporterMeterKey, DistributionSummary> batchSizeSummaries = new ConcurrentHashMap<>();
    private final ConcurrentMap<ExporterMeterKey, QueueGaugeBinding> queueGauges = new ConcurrentHashMap<>();
    /**
     * Serialises {@link #queueGauges} updates with {@link #syncQueueGauges}. Only exporter
     * lifecycle events contend for it — a session starting or an exporter being decommissioned —
     * never the write path, so the cost is nil and the alternative is not: "drop the binding, then
     * decide whether a gauge is still needed" read by two threads at once ends with the gauge
     * removed while an owner is live, or kept while none is.
     */
    private final Lock queueGaugeLock = new ReentrantLock();
    private final ConcurrentMap<String, Timer> deliveryLagTimers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Timer> ingestLagTimers = new ConcurrentHashMap<>();

    public ExportMetrics(MeterRegistry registry) {
        this(registry, DEFAULT_MAX_TRACKED_EXPORTERS);
    }

    public ExportMetrics(MeterRegistry registry, int maxTrackedExporters) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        if (maxTrackedExporters <= 0) {
            throw new IllegalArgumentException("maxTrackedExporters must be > 0, got: " + maxTrackedExporters);
        }
        this.maxTrackedExporters = maxTrackedExporters;

        Gauge.builder("onec.log.metrics.tracked.exporters", trackedExporters, Set::size)
                .description("Currently tracked exporter names (cardinality of per-exporter tagged metrics)")
                .register(registry);
    }

    public void initializeForDestination(String destination) {
        Objects.requireNonNull(destination, "destination must not be null");
        ExporterMeterKey key = ExporterMeterKey.ofDestination(destination);
        counters.computeIfAbsent(key, _ -> createCounter(destination));
        timers.computeIfAbsent(key, _ -> createTimer(destination));
        lostCounters.computeIfAbsent(key, _ -> createLostCounter(destination));
        DISCARD_REASONS.forEach(reason -> discardedCounter(destination, null, null, reason));
        preSeedDestinationOnlySeries(destination);
    }

    /**
     * @deprecated since 2.9.0 — without a qualifier two exporters of the same information base are
     * indistinguishable, and decommissioning one takes the other's meters with it. Use
     * {@link #initializeForExporter(String, String, String)}.
     */
    @Deprecated(since = "2.9.0")
    public void initializeForExporter(String destination, String exporterName) {
        initializeForExporter(destination, exporterName, null);
    }

    /**
     * Pre-registers the per-exporter meters of one exporter so its series exist before the first
     * event.
     *
     * @param destination      storage backend name (low-cardinality)
     * @param exporterName     exporter (database) name, guarded against cardinality blow-up
     * @param storageQualifier the exporter's storage qualifier ({@code ExporterKey#storageQualifier()});
     *                         null or blank means {@value #NO_QUALIFIER}
     */
    public void initializeForExporter(String destination, String exporterName,
                                      @Nullable String storageQualifier) {
        Objects.requireNonNull(destination, "destination must not be null");
        Objects.requireNonNull(exporterName, "exporterName must not be null");
        String effectiveName = guardCardinality(exporterName);
        ExporterMeterKey key = ExporterMeterKey.of(destination, effectiveName, storageQualifier);
        counters.computeIfAbsent(key, _ -> createCounterWithExporter(destination, effectiveName));
        timers.computeIfAbsent(key, _ -> createTimerWithExporter(destination, effectiveName));
        lostCounters.computeIfAbsent(key, _ -> createLostCounterWithExporter(destination, effectiveName));
        spilledExportCounters.computeIfAbsent(key,
                _ -> createSpilledExportCounter(destination, effectiveName));
        DISCARD_REASONS.forEach(reason ->
                discardedCounter(destination, effectiveName, storageQualifier, reason));
        ExporterMeterKey scoped = ExporterMeterKey.ofExporter(effectiveName, storageQualifier);
        queueBlockedCounters.computeIfAbsent(scoped, _ -> createQueueBlockedCounter(effectiveName));
        batchSizeSummaries.computeIfAbsent(scoped, _ -> createBatchSizeSummary(effectiveName));
        preSeedDestinationOnlySeries(destination);
    }

    /*
     * Why the per-exporter meters above are all seeded here rather than created on first use.
     *
     * Two reasons, and the second is load-bearing. Dashboards: "in a healthy system this stays at
     * zero" is unverifiable for a series that does not exist until the first anomaly, and
     * queue.blocked / spilled.exported are exactly such counters. Correctness: unregisterExporter
     * decides whether to unregister a meter by asking whether any surviving key of the same map
     * still points at it, and where the tag set cannot tell namesakes apart the two owners share
     * one meter. A lazily-created meter has no key for an owner that has not recorded yet, so an
     * exporter that never blocked would look like no owner at all and lose the series its namesake
     * is still feeding. Seeding gives every live exporter a key from the start.
     */

    /**
     * Pre-seeds the counters whose tag set is exactly {@code {destination}} so a dashboard shows
     * {@code 0} rather than "No data". Without this, "in a healthy system this stays at zero" is
     * unverifiable: the series would not exist until the first anomaly — and for
     * {@code cursor.failures} the runbook's post-upgrade {@code grep} would come back empty and
     * read as "no cursor failures".
     *
     * <p>Shared by both initializers on purpose. {@code EventLogExporter} calls exactly one of
     * them — the exporter-tagged one whenever an exporter name is known, i.e. always in the server —
     * so seeding only in {@link #initializeForDestination} would never run there. Calling
     * {@link #initializeForDestination} from {@link #initializeForExporter} instead is not an
     * option: it would register {@code onec.log.events.exported{destination}} next to
     * {@code {destination,exporter}}. The Prometheus registry exposes both tag sets under one name
     * (verified on micrometer 1.17 / prometheus-metrics 1.5, see
     * {@code ExportMetricsPrometheusContractTest}), so that seed would stand as a phantom zero series
     * beside the per-exporter ones — a row with an empty {@code exporter} in every
     * {@code sum by (exporter)} and every table panel. Only metrics tagged with nothing but
     * {@code destination} belong here.
     */
    private void preSeedDestinationOnlySeries(String destination) {
        cursorFailureCounters.computeIfAbsent(destination, this::createCursorFailureCounter);
        indexFallbackCounters.computeIfAbsent(destination, this::createIndexFallbackCounter);
        bulkUnattributedCounters.computeIfAbsent(destination, this::createBulkUnattributedCounter);
        rejectedCounters.computeIfAbsent(destination, this::createRejectedCounter);
    }

    public MeterRegistry getRegistry() {
        return registry;
    }

    public static @Nullable MeterRegistry registryOf(@Nullable ExportMetrics metrics) {
        return metrics != null ? metrics.getRegistry() : null;
    }

    public void recordExport(String destination, int count, long durationMs) {
        ExporterMeterKey key = ExporterMeterKey.ofDestination(destination);
        counters.computeIfAbsent(key, _ -> createCounter(destination)).increment(count);
        timers.computeIfAbsent(key, _ -> createTimer(destination))
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    /**
     * @deprecated since 2.9.0 — without a qualifier two exporters of the same information base
     * share one key. Use {@link #recordExport(String, String, String, int, long)}.
     */
    @Deprecated(since = "2.9.0")
    public void recordExport(String destination, String exporterName, int count, long durationMs) {
        recordExport(destination, exporterName, null, count, durationMs);
    }

    /**
     * @param destination      storage backend name (low-cardinality)
     * @param exporterName     exporter (database) name
     * @param storageQualifier the exporter's storage qualifier; null or blank means
     *                         {@value #NO_QUALIFIER}
     * @param count            number of exported events
     * @param durationMs       batch duration in milliseconds
     */
    public void recordExport(String destination, String exporterName,
                             @Nullable String storageQualifier, int count, long durationMs) {
        String effectiveName = guardCardinality(exporterName);
        ExporterMeterKey key = ExporterMeterKey.of(destination, effectiveName, storageQualifier);
        counters.computeIfAbsent(key, _ -> createCounterWithExporter(destination, effectiveName))
                .increment(count);
        timers.computeIfAbsent(key, _ -> createTimerWithExporter(destination, effectiveName))
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    private Counter createCounter(String destination) {
        return Counter.builder("onec.log.events.exported")
            .description("Total events exported")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    private Counter createCounterWithExporter(String destination, String exporterName) {
        return Counter.builder("onec.log.events.exported")
            .description("Total events exported")
            .tag(TAG_DESTINATION, destination)
            .tag(TAG_EXPORTER, exporterName)
            .register(registry);
    }

    private Timer createTimer(String destination) {
        return Timer.builder("onec.log.export.duration")
            .description("Export batch duration")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    private Timer createTimerWithExporter(String destination, String exporterName) {
        return Timer.builder("onec.log.export.duration")
            .description("Export batch duration")
            .tag(TAG_DESTINATION, destination)
            .tag(TAG_EXPORTER, exporterName)
            .register(registry);
    }

    /**
     * Records delivery lag — the gap between an event's source timestamp ({@code event.dateTime}) and the
     * moment it was durably written to the destination. Feeds acceptance criterion #5 and 1C-pipeline
     * alerting. The caller converts the event's {@code LocalDateTime} to an {@code Instant} using the
     * configured time zone before computing the gap. Non-positive lags (clock skew / future timestamps)
     * are ignored.
     *
     * @param destination storage backend name (low-cardinality)
     * @param lag         measured delivery lag; ignored if null or negative
     */
    public void recordDeliveryLag(String destination, Duration lag) {
        recordLag(deliveryLagTimers, "onec.log.delivery.lag", "Delivery lag (event time to write)",
                destination, lag);
    }

    /**
     * Records ingest lag — the gap between an event's source timestamp and the moment it was read from the
     * log into the pipeline. Separating it from {@link #recordDeliveryLag} distinguishes source latency
     * from pipeline latency (queue + write). Non-positive lags are ignored.
     *
     * @param destination storage backend name (low-cardinality)
     * @param lag         measured ingest lag; ignored if null or negative
     */
    public void recordIngestLag(String destination, Duration lag) {
        recordLag(ingestLagTimers, "onec.log.ingest.lag", "Ingest lag (event time to read)",
                destination, lag);
    }

    private void recordLag(ConcurrentMap<String, Timer> timerMap, String meterName, String description,
                           String destination, Duration lag) {
        if (lag == null || lag.isNegative()) {
            return;
        }
        Timer timer = timerMap.computeIfAbsent(destination, dest -> Timer.builder(meterName)
                .description(description)
                .tag(TAG_DESTINATION, dest)
                .register(registry));
        timer.record(lag);
    }

    /**
     * Records events that will never reach the destination: neither the storage nor the spill buffer
     * took them, and the cursor has moved past them (ADR-0012).
     *
     * <p><strong>Restricted:</strong> only {@code EventLogExporter} may call this (or the tagged
     * overload below) — only it knows when the cursor moves past a batch. A storage that accounts its
     * own failure double-counts — with the spill buffer on, whatever exception it raises spills the
     * batch, which is replayed rather than lost, and the exporter accounts the outcome anyway. See the
     * ownership contract on {@code EventLogExporter.WriteOutcome}; it is enforced by
     * {@code LostAccountingOwnershipTest}.
     *
     * <p>{@code int} is its 2.8 signature, kept for binary compatibility; the namesake-isolating
     * overload takes a {@code long}.
     *
     * @param destination storage backend name (low-cardinality)
     * @param count       number of lost events; non-positive values are ignored
     */
    public void recordLostItems(String destination, int count) {
        if (count <= 0) {
            return;
        }

        Counter counter = lostCounters.computeIfAbsent(ExporterMeterKey.ofDestination(destination),
                _ -> createLostCounter(destination));
        counter.increment(count);
    }

    /**
     * Per-exporter variant of {@link #recordLostItems(String, int)}; the same ownership restriction
     * applies.
     *
     * @param destination  storage backend name (low-cardinality)
     * @param exporterName exporter name, guarded against cardinality explosion
     * @param count        number of lost events; non-positive values are ignored
     */
    @Deprecated(since = "2.9.0")
    public void recordLostItems(String destination, String exporterName, int count) {
        recordLostItems(destination, exporterName, null, count);
    }

    /**
     * Per-exporter variant of {@link #recordLostItems(String, int)} that isolates namesakes; the
     * same ownership restriction applies.
     *
     * @param destination      storage backend name (low-cardinality)
     * @param exporterName     exporter name, guarded against cardinality explosion
     * @param storageQualifier the exporter's storage qualifier; null or blank means
     *                         {@value #NO_QUALIFIER}
     * @param count            number of lost events; non-positive values are ignored
     */
    public void recordLostItems(String destination, String exporterName,
                                @Nullable String storageQualifier, long count) {
        if (count <= 0) {
            return;
        }
        String effectiveName = guardCardinality(exporterName);
        Counter counter = lostCounters.computeIfAbsent(
                ExporterMeterKey.of(destination, effectiveName, storageQualifier),
                _ -> createLostCounterWithExporter(destination, effectiveName));
        counter.increment(count);
    }

    /**
     * Records events the session did not deliver and the cursor did not move past — so, with a
     * persisted cursor, they are re-read after a restart: the queue remainder, a batch abandoned in
     * flight, and a batch neither the storage nor the spill buffer took that the cursor did not reach
     * before the session ended.
     *
     * <p>Deliberately <em>not</em> {@code events.lost}: counting a restart's leftovers as loss inflates
     * the very SLO metric this pipeline is judged on, in its most common situation. The caller decides
     * which it is — the exporter accounts a discard only when it can persist its cursor, and a real
     * loss otherwise.
     *
     * <p>Caveat for dashboards: a discard is not a delivery guarantee. If the {@code .lgp} file is
     * rotated away by 1C before the restart, the reader falls back to a fresh position and those
     * events are gone after all.
     *
     * @param destination  storage backend name (low-cardinality)
     * @param exporterName exporter name, or null when the exporter is not named
     * @param reason       one of {@link #DISCARD_REASON_SHUTDOWN},
     *                     {@link #DISCARD_REASON_QUEUE_FULL_ON_CANCEL}, {@link #DISCARD_REASON_IN_FLIGHT},
     *                     {@link #DISCARD_REASON_CURSOR_HELD}
     * @param count        number of discarded events; non-positive values are ignored
     */
    @Deprecated(since = "2.9.0")
    public void recordDiscarded(String destination, @Nullable String exporterName,
                                String reason, int count) {
        recordDiscarded(destination, exporterName, null, reason, count);
    }

    /**
     * Namesake-isolating variant of
     * {@link #recordDiscarded(String, String, String, int)}.
     *
     * @param destination      storage backend name (low-cardinality)
     * @param exporterName     exporter name, or null when the exporter is not named
     * @param storageQualifier the exporter's storage qualifier; null or blank means
     *                         {@value #NO_QUALIFIER}
     * @param reason           one of {@link #DISCARD_REASON_SHUTDOWN},
     *                         {@link #DISCARD_REASON_QUEUE_FULL_ON_CANCEL},
     *                         {@link #DISCARD_REASON_IN_FLIGHT}, {@link #DISCARD_REASON_CURSOR_HELD}
     * @param count            number of discarded events; non-positive values are ignored
     */
    public void recordDiscarded(String destination, @Nullable String exporterName,
                                @Nullable String storageQualifier, String reason, long count) {
        if (count <= 0) {
            return;
        }
        String effectiveName = exporterName != null ? guardCardinality(exporterName) : null;
        discardedCounter(destination, effectiveName, storageQualifier, reason).increment(count);
    }

    /**
     * Key of {@link #discardedCounters}. A record rather than a concatenated string because exporter
     * names come from user configuration: whichever separator we picked could appear inside a name,
     * collide two keys and make {@link #unregisterExporter(String)} remove a series that belongs to a
     * different exporter.
     */
    private record DiscardKey(String destination, @Nullable String exporter, String qualifier,
                              String reason) implements ExporterScopedKey {

        /** Whether the key is one of those {@link #unregisterExporter} takes down for this exporter. */
        boolean ownedBy(String exporterName, String exporterQualifier) {
            return exporterName.equals(exporter) && exporterQualifier.equals(qualifier);
        }
    }

    private Counter discardedCounter(String destination, @Nullable String exporterName,
                                     @Nullable String storageQualifier, String reason) {
        DiscardKey key = new DiscardKey(destination, exporterName,
                qualifierFor(exporterName, storageQualifier), reason);
        return discardedCounters.computeIfAbsent(key, _ -> {
            Counter.Builder builder = Counter.builder("onec.log.events.discarded")
                    .description("Events not delivered that the cursor did not move past; "
                            + "re-read on restart when the cursor persists")
                    .tag(TAG_DESTINATION, destination)
                    .tag(TAG_REASON, reason);
            if (exporterName != null) {
                builder.tag(TAG_EXPORTER, exporterName);
            }
            return builder.register(registry);
        });
    }

    private Counter createLostCounter(String destination) {
        return Counter.builder("onec.log.events.lost")
            .description("Events not delivered that the cursor moved past; never re-read")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    private Counter createLostCounterWithExporter(String destination, String exporterName) {
        return Counter.builder("onec.log.events.lost")
            .description("Events not delivered that the cursor moved past; never re-read")
            .tag(TAG_DESTINATION, destination)
            .tag(TAG_EXPORTER, exporterName)
            .register(registry);
    }

    public void recordRead(String source, int count, long durationMs) {
        Counter counter = readCounters.computeIfAbsent(source, this::createReadCounter);
        counter.increment(count);

        Timer timer = readTimers.computeIfAbsent(source, this::createReadTimer);
        timer.record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    private Counter createReadCounter(String source) {
        return Counter.builder("onec.log.events.read")
            .description("Total events read and converted")
            .tag(TAG_SOURCE, source)
            .register(registry);
    }

    private Timer createReadTimer(String source) {
        return Timer.builder("onec.log.read.duration")
            .description("Event reading and conversion duration")
            .tag(TAG_SOURCE, source)
            .register(registry);
    }

    /**
     * Records a successful query operation with its duration.
     *
     * @param destination storage backend name (e.g., "clickhouse")
     * @param durationMs  query duration in milliseconds
     */
    public void recordQuery(String destination, long durationMs) {
        Counter counter = queryCounters.computeIfAbsent(destination, this::createQueryCounter);
        counter.increment();

        Timer timer = queryTimers.computeIfAbsent(destination, this::createQueryTimer);
        timer.record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    /**
     * Records a failed query operation.
     *
     * @param destination storage backend name (e.g., "clickhouse")
     */
    public void recordQueryError(String destination) {
        Counter counter = queryErrorCounters.computeIfAbsent(destination, this::createQueryErrorCounter);
        counter.increment();
    }

    private Counter createQueryCounter(String destination) {
        return Counter.builder("onec.log.query.executed")
            .description("Total query operations")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    private Timer createQueryTimer(String destination) {
        return Timer.builder("onec.log.query.duration")
            .description("Query operation duration")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    private Counter createQueryErrorCounter(String destination) {
        return Counter.builder("onec.log.query.errors")
            .description("Total failed query operations")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    /**
     * Records one failed cursor save <em>attempt</em> for the given storage destination.
     *
     * <p>Attempts, not lost watermarks: {@code CursorWatermarkPersister} retries a pending
     * watermark every {@code retryDelay}, so a storage outage produces a steady increment that
     * {@code rate()} can alert on, while a value that is eventually persisted still counted every
     * failed try before it. A restart re-reads from the previous cursor in the worst case
     * (duplicates, never loss), so this counter measures cursor-storage health, not data loss.
     *
     * @param destination storage backend name (e.g., "logstash")
     */
    public void recordCursorFailure(String destination) {
        Counter counter = cursorFailureCounters.computeIfAbsent(destination, this::createCursorFailureCounter);
        counter.increment();
    }

    private Counter createCursorFailureCounter(String destination) {
        return Counter.builder("onec.log.cursor.failures")
            .description("Failed cursor save attempts (each retry counts)")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    /**
     * Records events the backend accepted the request for but explicitly rejected (OTLP
     * {@code partial_success.rejected_log_records}).
     *
     * <p><strong>This is a real, unrecoverable loss channel that deliberately does not go through
     * {@code events.lost}.</strong> The protocol does not say <em>which</em> records were rejected, so
     * failing the batch would replay every accepted record alongside them, forever — the rejections are
     * data rejections and would recur identically. A green {@code events.lost} therefore does not mean
     * "nothing was lost" on such a destination; this counter must be watched next to it.
     *
     * @param destination storage backend name (e.g., "alloy")
     * @param count       number of rejected events; non-positive values are ignored
     */
    public void recordRejected(String destination, int count) {
        if (count <= 0) {
            return;
        }
        rejectedCounters.computeIfAbsent(destination, this::createRejectedCounter).increment(count);
    }

    private Counter createRejectedCounter(String destination) {
        return Counter.builder("onec.log.events.rejected")
            .description("Events explicitly rejected by the backend after it accepted the request")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    /**
     * Records events covered by a bulk response that reported errors the storage could not attribute
     * to individual documents (empty, truncated or error-free {@code items} against
     * {@code errors: true}).
     *
     * <p>Must be called on the <strong>first</strong> response for an index batch only. The bulk
     * response handler runs once per retry attempt, so counting on every attempt would report the same
     * events two or three times over and make this counter incomparable with
     * {@code onec.log.events.exported}. The first response is also the one that characterises the
     * backend; later attempts describe our own retries.
     *
     * <p>Not {@code events.lost}: the affected events are retried and then failed for spill/replay, so
     * their outcome is owned by the exporter. See {@code LostAccountingOwnershipTest}.
     *
     * @param destination storage backend name (e.g., "elasticsearch")
     * @param count       number of affected events; non-positive values are ignored
     */
    public void recordBulkUnattributed(String destination, int count) {
        if (count <= 0) {
            return;
        }
        bulkUnattributedCounters.computeIfAbsent(destination, this::createBulkUnattributedCounter)
            .increment(count);
    }

    private Counter createBulkUnattributedCounter(String destination) {
        return Counter.builder("onec.log.events.bulk.unattributed")
            .description("Events in bulk responses that reported errors without per-document attribution")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    /**
     * Records events routed to the {@code -unknown} index because their timestamp could not be read.
     *
     * <p>The events are still delivered — this is degraded routing, not loss. A dropped element (a
     * {@code null} entry in the batch) is deliberately <em>not</em> counted here: mixing a real drop
     * into a meter named "fallback" would misread against {@code events.lost} /
     * {@code events.discarded}, which are split precisely on recoverable-vs-not. Drops are logged
     * instead.
     *
     * @param destination storage backend name
     * @param count       number of affected events; non-positive values are ignored
     */
    public void recordIndexFallback(String destination, int count) {
        if (count <= 0) {
            return;
        }
        indexFallbackCounters.computeIfAbsent(destination, this::createIndexFallbackCounter)
            .increment(count);
    }

    private Counter createIndexFallbackCounter(String destination) {
        return Counter.builder("onec.log.events.index.fallback")
            .description("Events routed to the -unknown index because their timestamp was unreadable")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    /**
     * Records events spilled to disk when primary storage is unavailable.
     *
     * @param destination storage backend name
     * @param count       number of events spilled
     */
    public void recordSpilled(String destination, int count) {
        if (count <= 0) {
            return;
        }

        Counter counter = spilledCounters.computeIfAbsent(destination, d ->
                Counter.builder("onec.log.events.spilled")
                    .description("Total events spilled to disk")
                    .tag(TAG_DESTINATION, d)
                    .register(registry));
        counter.increment(count);
    }

    /**
     * Records that a batch from the writer pipeline was redirected to the spill buffer
     * instead of reaching primary storage. Distinct from {@link #recordLostItems(String, int)}
     * — spilled items are still durably stored and will be replayed.
     *
     * <p>Use this to track per-exporter throughput including degraded paths, so SLO
     * "total processed events" includes both exported and spilled batches.
     *
     * @param destination  storage backend name (e.g., {@code "clickhouse"})
     * @param exporterName exporter name (database name)
     * @param count        number of events spilled by this batch; ignored if {@code <= 0}
     */
    @Deprecated(since = "2.9.0")
    public void recordSpilledExport(String destination, String exporterName, int count) {
        recordSpilledExport(destination, exporterName, null, count);
    }

    /**
     * Namesake-isolating variant of {@link #recordSpilledExport(String, String, int)}.
     *
     * @param destination      storage backend name (e.g., {@code "clickhouse"})
     * @param exporterName     exporter name (database name)
     * @param storageQualifier the exporter's storage qualifier; null or blank means
     *                         {@value #NO_QUALIFIER}
     * @param count            number of events spilled by this batch; ignored if {@code <= 0}
     */
    public void recordSpilledExport(String destination, String exporterName,
                                    @Nullable String storageQualifier, int count) {
        if (count <= 0) {
            return;
        }
        String effectiveName = guardCardinality(exporterName);
        ExporterMeterKey key = ExporterMeterKey.of(destination, effectiveName, storageQualifier);
        Counter counter = spilledExportCounters.computeIfAbsent(key,
                _ -> createSpilledExportCounter(destination, effectiveName));
        counter.increment(count);
    }

    private Counter createSpilledExportCounter(String destination, String exporterName) {
        return Counter.builder("onec.log.events.spilled.exported")
                .description("Events redirected to spill buffer from the writer pipeline")
                .tag(TAG_DESTINATION, destination)
                .tag(TAG_EXPORTER, exporterName)
                .register(registry);
    }

    /**
     * Records events replayed from disk spill back to primary storage.
     *
     * @param destination storage backend name
     * @param count       number of events replayed
     */
    public void recordSpillReplayed(String destination, int count) {
        if (count <= 0) {
            return;
        }

        Counter counter = spillReplayedCounters.computeIfAbsent(destination, d ->
                Counter.builder("onec.log.events.spill.replayed")
                    .description("Total events replayed from disk spill")
                    .tag(TAG_DESTINATION, d)
                    .register(registry));
        counter.increment(count);
    }

    /**
     * Records events dropped because the spill buffer is full.
     *
     * @param destination storage backend name
     * @param count       number of events dropped
     */
    public void recordSpillDropped(String destination, int count) {
        if (count <= 0) {
            return;
        }

        Counter counter = spillDroppedCounters.computeIfAbsent(destination, d ->
                Counter.builder("onec.log.events.spill.dropped")
                    .description("Total events dropped due to spill buffer limit")
                    .tag(TAG_DESTINATION, d)
                    .register(registry));
        counter.increment(count);
    }

    /**
     * Records a failed attempt to establish where the spill buffer's size budget starts.
     *
     * <p>Ticks only while the starting point is still unknown — that is, before the writer has ever
     * managed to list its own directory. A later failure to re-measure is a different state and must
     * not tick here: by then the counter is maintained incrementally and is still correct, merely
     * unverified. Conflating the two would make the series mean "the filesystem hiccuped" instead of
     * "the {@code max-size-mb} budget is under-counting right now".
     *
     * <p>A counter rather than a 0/1 gauge on purpose. The state is one-shot per writer and normally
     * lasts under one replay interval, so a gauge would cost a registration lifecycle for a series
     * pinned at 1 forever in every healthy installation. As a counter, a non-zero
     * {@code increase(...)} over a recent window is exactly "still unconfirmed", and it goes quiet by
     * itself once the size is latched.
     *
     * @param destination storage backend name
     */
    public void recordSpillSizeUnconfirmed(String destination) {
        Counter counter = spillSizeUnconfirmedCounters.computeIfAbsent(destination, d ->
                Counter.builder("onec.log.spill.size.unconfirmed")
                    .description("Failed attempts to establish the spill buffer's size baseline")
                    .tag(TAG_DESTINATION, d)
                    .register(registry));
        counter.increment();
    }

    /**
     * Records that the spill buffer hit its size limit and rejected a batch.
     *
     * @param destination storage backend name
     */
    public void recordSpillBufferFull(String destination) {
        Counter counter = spillBufferFullCounters.computeIfAbsent(destination, d ->
                Counter.builder("onec.log.spill.buffer.full")
                    .description("Number of times the spill buffer was full and rejected writes")
                    .tag(TAG_DESTINATION, d)
                    .register(registry));
        counter.increment();
    }

    /**
     * Records that {@code FallbackEventLogWriter.close()} armed the spill buffer while writes were
     * still in flight, i.e. the drain ran out of budget.
     *
     * <p><strong>Counts occurrences, not events.</strong> One increment per close that gave up, no
     * matter how many writes were outstanding: the decorator tracks a count of batches, and how many
     * events each holds is not known there. A counter scaled by batches would invite comparison with
     * {@code onec.log.events.lost}, which counts events. The number of outstanding writes goes to the
     * WARN line instead. Where the events of those batches end up — {@code onec.log.events.lost}, or
     * {@code onec.log.events.discarded} with {@code reason} {@code in_flight} or {@code cursor_held} —
     * is accounted by the exporter (ADR-0012).
     *
     * @param destination storage backend name
     */
    public void recordSpillDrainTimeout(String destination) {
        Counter counter = spillDrainTimeoutCounters.computeIfAbsent(destination, d ->
                Counter.builder("onec.log.spill.drain.timeout")
                    .description("Number of times the close-time spill drain expired with writes in flight")
                    .tag(TAG_DESTINATION, d)
                    .register(registry));
        counter.increment();
    }

    /**
     * Records spill files evicted during cleanup.
     *
     * @param destination        storage backend name
     * @param deletedByTtl       number of files removed because they exceeded TTL
     * @param deletedByEviction  number of files removed because the buffer exceeded its size limit
     */
    public void recordSpillEvicted(String destination, int deletedByTtl, int deletedByEviction) {
        if (deletedByTtl > 0) {
            Counter counter = spillEvictedTtlCounters.computeIfAbsent(destination, d ->
                    Counter.builder("onec.log.spill.evicted.files")
                            .description("Spill files evicted during cleanup")
                            .tag(TAG_DESTINATION, d)
                            .tag("reason", "ttl")
                            .register(registry));
            counter.increment(deletedByTtl);
        }
        if (deletedByEviction > 0) {
            Counter counter = spillEvictedSizeCounters.computeIfAbsent(destination, d ->
                    Counter.builder("onec.log.spill.evicted.files")
                            .description("Spill files evicted during cleanup")
                            .tag(TAG_DESTINATION, d)
                            .tag("reason", "size")
                            .register(registry));
            counter.increment(deletedByEviction);
        }
    }

    /**
     * Records the latency of replaying a single spill file back to primary storage.
     *
     * @param destination storage backend name
     * @param durationMs  elapsed time in milliseconds
     */
    public void recordSpillReplayDuration(String destination, long durationMs) {
        Timer timer = spillReplayTimers.computeIfAbsent(destination, d ->
                Timer.builder("onec.log.spill.replay.duration")
                        .description("Latency of replaying a single spill file to primary storage")
                        .tag(TAG_DESTINATION, d)
                        .publishPercentiles(0.5, 0.95, 0.99)
                        .register(registry));
        timer.record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    /**
     * Records that the producer blocked because the queue was full.
     *
     * @param exporterName exporter name (database name)
     */
    @Deprecated(since = "2.9.0")
    public void recordQueueBlocked(String exporterName) {
        recordQueueBlocked(exporterName, null);
    }

    /**
     * Records that the producer blocked because the queue was full.
     *
     * <p>The tag set is {@code {exporter}} — {@code OnecLogThreadStarvation} joins on it, and
     * {@code ExportMetricsPrometheusContractTest} pins it — so namesakes necessarily share one
     * series and their blocks add up. What the qualifier buys is decommissioning: the series
     * survives until the <em>last</em> namesake is unregistered.
     *
     * @param exporterName     exporter name (database name)
     * @param storageQualifier the exporter's storage qualifier; null or blank means
     *                         {@value #NO_QUALIFIER}
     */
    public void recordQueueBlocked(String exporterName, @Nullable String storageQualifier) {
        String safeName = guardCardinality(exporterName);
        Counter counter = queueBlockedCounters.computeIfAbsent(
                ExporterMeterKey.ofExporter(safeName, storageQualifier),
                _ -> createQueueBlockedCounter(safeName));
        counter.increment();
    }

    /**
     * Records the actual batch size written to storage.
     *
     * @param exporterName exporter name (database name)
     * @param batchSize    number of events in the batch
     */
    @Deprecated(since = "2.9.0")
    public void recordBatchSize(String exporterName, int batchSize) {
        recordBatchSize(exporterName, null, batchSize);
    }

    /**
     * Records the actual batch size written to storage. Tag set and namesake behaviour are as in
     * {@link #recordQueueBlocked(String, String)}.
     *
     * @param exporterName     exporter name (database name)
     * @param storageQualifier the exporter's storage qualifier; null or blank means
     *                         {@value #NO_QUALIFIER}
     * @param batchSize        number of events in the batch
     */
    public void recordBatchSize(String exporterName, @Nullable String storageQualifier, int batchSize) {
        String safeName = guardCardinality(exporterName);
        DistributionSummary summary = batchSizeSummaries.computeIfAbsent(
                ExporterMeterKey.ofExporter(safeName, storageQualifier),
                _ -> createBatchSizeSummary(safeName));
        summary.record(batchSize);
    }

    private Counter createQueueBlockedCounter(String exporterName) {
        return Counter.builder("onec.log.queue.blocked")
                .description("Times producer blocked on full queue")
                .tag(TAG_EXPORTER, exporterName)
                .register(registry);
    }

    private DistributionSummary createBatchSizeSummary(String exporterName) {
        return DistributionSummary.builder("onec.log.export.batch.size")
                .description("Actual batch size written to storage")
                .tag(TAG_EXPORTER, exporterName)
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
    }

    /**
     * @deprecated since 2.9.0 — without a qualifier two exporters of the same information base
     * share one binding. Use {@link #registerQueueGauge(String, String, Supplier, Supplier)}.
     */
    @Deprecated(since = "2.9.0")
    public void registerQueueGauge(String exporterName,
                                    Supplier<Number> queueSizeGauge,
                                    Supplier<Number> queueCapacityGauge) {
        registerQueueGauge(exporterName, null, queueSizeGauge, queueCapacityGauge);
    }

    /**
     * Registers the queue size/capacity gauges of one exporter.
     *
     * <p><b>Why the suppliers are kept and the gauges are not.</b> The gauge id is
     * {@code {exporter}} — the recording rule reads it that way and
     * {@code ExportMetricsPrometheusContractTest} pins it — so namesakes cannot have a series each,
     * and {@code Gauge.Builder.register} is get-or-create, so both namesakes are handed the one
     * shared meter. Holding {@code Gauge} objects would give each of them its own handle to it, and
     * removing any one handle would unregister the live series by id. Keeping only the suppliers
     * makes {@link #syncQueueGauges} the single place that owns the meter: it registers the pair
     * once, reading every live owner through the map on scrape, and drops it only when the last
     * owner is gone. Both of its call sites rely on that — registration, so a new session's queue
     * is counted without a re-register, and decommission, so the survivor keeps a live series
     * instead of losing it with its namesake.
     *
     * @param exporterName       exporter name (database name)
     * @param storageQualifier   the exporter's storage qualifier; null or blank means
     *                           {@value #NO_QUALIFIER}
     * @param queueSizeGauge     supplier returning the current queue size
     * @param queueCapacityGauge supplier returning the queue capacity
     */
    public void registerQueueGauge(String exporterName,
                                    @Nullable String storageQualifier,
                                    Supplier<Number> queueSizeGauge,
                                    Supplier<Number> queueCapacityGauge) {
        String safeName = guardCardinality(exporterName);
        queueGaugeLock.lock();
        try {
            queueGauges.put(ExporterMeterKey.ofExporter(safeName, storageQualifier),
                    new QueueGaugeBinding(queueSizeGauge, queueCapacityGauge));
            syncQueueGauges(safeName);
        } finally {
            queueGaugeLock.unlock();
        }
    }

    /** Suppliers of one exporter's queue gauges; the meters themselves belong to the registry. */
    private record QueueGaugeBinding(Supplier<Number> size, Supplier<Number> capacity) {}

    /**
     * Makes the registry agree with {@link #queueGauges}: one pair of gauges per exporter name
     * while it has at least one owner, none once its last owner is gone. Must be called holding
     * {@link #queueGaugeLock}.
     *
     * <p>The gauges read the map rather than one owner's suppliers, and are registered once —
     * {@code Gauge.Builder.register} is get-or-create, so a second session's call is a no-op. That
     * is the whole point: with {@code {exporter}} as the tag set the two namesakes cannot have a
     * series each, and picking a winner to bind meant re-registering on every session start, which
     * left a scrape-sized hole where the series did not exist, made the reported queue jump between
     * namesakes, and pinned the loser's {@code ArrayBlockingQueue} in the registry until the next
     * rebind. Summing is also what the consumers already assume:
     * {@code onec_log:queue_latency_seconds} divides this by the drain rate summed over the
     * exporter's destinations, and {@code OnecLogThreadStarvation} joins it with a
     * {@code queue.blocked} that likewise counts both namesakes.
     */
    private void syncQueueGauges(String exporterName) {
        boolean owned = queueGauges.keySet().stream()
                .anyMatch(key -> exporterName.equals(key.exporter()));
        if (!owned) {
            removeMeter(registry.find("onec.log.queue.size").tag(TAG_EXPORTER, exporterName).gauge());
            removeMeter(registry.find("onec.log.queue.capacity").tag(TAG_EXPORTER, exporterName).gauge());
            return;
        }
        if (registry.find("onec.log.queue.size").tag(TAG_EXPORTER, exporterName).gauge() == null) {
            Gauge.builder("onec.log.queue.size", () -> sumOverOwners(exporterName, QueueGaugeBinding::size))
                    .description("Current queue size")
                    .tag(TAG_EXPORTER, exporterName)
                    .register(registry);
        }
        if (registry.find("onec.log.queue.capacity").tag(TAG_EXPORTER, exporterName).gauge() == null) {
            Gauge.builder("onec.log.queue.capacity", () -> sumOverOwners(exporterName, QueueGaugeBinding::capacity))
                    .description("Queue capacity")
                    .tag(TAG_EXPORTER, exporterName)
                    .register(registry);
        }
    }

    /** Sums one supplier across every live owner of {@code exporterName}; read on scrape. */
    private double sumOverOwners(String exporterName,
                                 Function<QueueGaugeBinding, Supplier<Number>> which) {
        double total = 0;
        for (var entry : queueGauges.entrySet()) {
            if (!exporterName.equals(entry.getKey().exporter())) {
                continue;
            }
            Number value = which.apply(entry.getValue()).get();
            if (value != null) {
                total += value.doubleValue();
            }
        }
        return total;
    }

    /**
     * Key of the per-exporter meter maps.
     *
     * <p>The exporter (database) name is not an identity: since 2.5 two exporters of one information
     * base may write to different storages, and {@code ExporterKey#storageQualifier()} is what tells
     * them apart — it is also exactly what {@code ExportersManager} passes to
     * {@link #unregisterExporter(String, String)}. {@code destination} is part of the key too,
     * because it is part of the meter's tag set: keying without it made the second exporter's events
     * land on the first one's {@code destination} (issue #62).
     *
     * <p>A record rather than a joined string for the same reason as {@link DiscardKey}: the
     * components come from user configuration and no separator is safe.
     *
     * @param destination storage backend name, or null for the meters whose tag set is
     *                    {@code {exporter}} only ({@code queue.blocked}, {@code export.batch.size},
     *                    the queue gauges)
     * @param exporter    exporter (database) name, or null for the destination-only series
     *                    registered by {@link #initializeForDestination}
     * @param qualifier   the exporter's storage qualifier, {@value #NO_QUALIFIER} when absent
     */
    private record ExporterMeterKey(@Nullable String destination, @Nullable String exporter,
                                    String qualifier) implements ExporterScopedKey {

        static ExporterMeterKey ofDestination(String destination) {
            return new ExporterMeterKey(destination, null, NO_QUALIFIER);
        }

        static ExporterMeterKey of(String destination, String exporter, @Nullable String qualifier) {
            return new ExporterMeterKey(destination, exporter, qualifierFor(exporter, qualifier));
        }

        static ExporterMeterKey ofExporter(String exporter, @Nullable String qualifier) {
            return new ExporterMeterKey(null, exporter, qualifierFor(exporter, qualifier));
        }

        /** Whether the key is one of those {@link #unregisterExporter} takes down for this exporter. */
        boolean ownedBy(String exporterName, String exporterQualifier) {
            return exporterName.equals(exporter) && exporterQualifier.equals(qualifier);
        }
    }

    private static String normalizeQualifier(@Nullable String storageQualifier) {
        return storageQualifier == null || storageQualifier.isBlank() ? NO_QUALIFIER : storageQualifier;
    }

    /**
     * The qualifier a key should carry.
     *
     * <p>Exporters aggregated under {@value #OVERFLOW_EXPORTER} share one bucket by definition:
     * their meters have the same id, and the bucket is deliberately never unregistered. Keeping
     * their qualifiers apart would add a map entry per overflowed exporter that all point at that
     * one meter and that {@link #unregisterExporter(String, String)} can never match — it is called
     * with the exporter's real name, not the sentinel. Collapsing them keeps the maps as flat as
     * the bucket they describe.
     */
    private static String qualifierFor(@Nullable String exporterName, @Nullable String storageQualifier) {
        return OVERFLOW_EXPORTER.equals(exporterName)
                ? NO_QUALIFIER
                : normalizeQualifier(storageQualifier);
    }

    /**
     * Key of the series one exporter keeps for one storage, all tagged
     * {@code {destination, exporter, qualifier}}: the spill buffer's gauges and counters, the cursor's
     * pending gauge, which every exporter has, spill or not, and the storage's circuit breaker meters
     * (those add {@code name}). A record for the same reason as
     * {@link DiscardKey}: the components come from user configuration and no separator is safe to join
     * them with.
     *
     * <p>Unlike {@link ExporterMeterKey}, no two keys share a meter — the three tags are the meter's
     * id — so removal needs no shared-meter check.
     */
    private record ExporterStorageKey(String destination, String exporter, String qualifier)
            implements ExporterScopedKey {

        /** Whether the key is one of those {@link #unregisterExporter} takes down for this exporter. */
        boolean ownedBy(String exporterName, String exporterQualifier) {
            return exporterName.equals(exporter) && exporterQualifier.equals(qualifier);
        }

        /** The {@code destination}, {@code exporter} and {@code qualifier} tags of the key's series. */
        Tags tags() {
            return Tags.of(TAG_DESTINATION, destination, TAG_EXPORTER, exporter, TAG_QUALIFIER, qualifier);
        }
    }

    /**
     * Registers the pending-files/pending-bytes gauges of one exporter's spill buffer.
     *
     * <p><b>Why three tags and not just {@code destination}.</b> Every exporter owns its own buffer, so
     * a destination-only meter id is shared by all of them; Micrometer keeps the first registration and
     * silently drops the rest, leaving every buffer but one invisible — even for different databases.
     *
     * <p><b>Why previous meters are removed first.</b> A storage is created per exporter <em>session</em>,
     * not once per process, and {@code Gauge.Builder.register} is first-wins. Without the removal the
     * gauge would stay bound to the very first session's writer: after that writer is closed its
     * {@code pendingBytes} stops moving, so the series freezes at a stale value and keeps the dead
     * writer reachable.
     *
     * <p><b>Registers two gauges, not three.</b> Callers that can measure the buffer's temp-file bytes
     * should use {@link #registerSpillGauges(String, String, String, SpillGaugeSources)};
     * this overload is for callers that cannot, and it publishes no
     * {@code onec.log.spill.temp.bytes} series at all rather than one pinned at zero. An absent series
     * is read as unknown, a zeroed one as an answer — and "no temp files" is an answer this caller
     * does not have. Kept rather than removed: it is published API and the deprecated backend-only
     * overload below routes through it.
     *
     * @param destination       storage backend name
     * @param exporterName      exporter (database) name; guarded against cardinality blow-up
     * @param storageQualifier  per-exporter discriminator; null or blank becomes {@value #NO_QUALIFIER}
     * @param pendingFilesGauge supplier returning the number of pending spill files
     * @param pendingBytesGauge supplier returning the total size of pending spill files in bytes
     */
    public void registerSpillGauges(String destination, String exporterName,
                                     @Nullable String storageQualifier,
                                     Supplier<Number> pendingFilesGauge,
                                     Supplier<Number> pendingBytesGauge) {
        registerSpillMeters(destination, exporterName, storageQualifier,
                key -> List.of(
                        pendingFilesGauge(key, pendingFilesGauge),
                        pendingBytesGauge(key, pendingBytesGauge)));
    }

    /**
     * Same as {@link #registerSpillGauges(String, String, String, Supplier, Supplier)}, plus the
     * buffer's temp-file bytes.
     *
     * <p>A separate meter rather than a term in {@code pending.bytes}: those two numbers answer
     * different questions. {@code pending.bytes} is recoverable data awaiting replay and is what the
     * {@code max-size-mb} budget caps; temp-file bytes are disk occupied by nothing recoverable, and
     * folding them into the budget would make eviction destroy real batches (ADR-0005). Together they
     * reconcile the buffer against {@code du}.
     *
     * <p>Named for what it measures, not for what it usually means: the series counts every
     * {@code .tmp}, and a write in flight is indistinguishable from an orphan by name.
     *
     * @param destination        storage backend name
     * @param exporterName       exporter (database) name; guarded against cardinality blow-up
     * @param storageQualifier   per-exporter discriminator; null or blank becomes {@value #NO_QUALIFIER}
     * @param pendingFilesGauge  supplier returning the number of pending spill files
     * @param pendingBytesGauge  supplier returning the total size of pending spill files in bytes
     * @param tempFileBytesGauge supplier returning the bytes held by temp files as of the last sweep
     */
    public void registerSpillGauges(String destination, String exporterName,
                                     @Nullable String storageQualifier,
                                     Supplier<Number> pendingFilesGauge,
                                     Supplier<Number> pendingBytesGauge,
                                     Supplier<Number> tempFileBytesGauge) {
        registerSpillMeters(destination, exporterName, storageQualifier,
                key -> List.of(
                        pendingFilesGauge(key, pendingFilesGauge),
                        pendingBytesGauge(key, pendingBytesGauge),
                        tempFileBytesGauge(key, tempFileBytesGauge)));
    }

    /**
     * Where the gauges of one exporter's spill buffer read from.
     *
     * @param pendingFiles         number of spill files awaiting replay
     * @param pendingBytes         bytes of spill files awaiting replay — what {@code max-size-mb} caps
     * @param tempFileBytes        bytes held by spill temp files as of the last sweep
     * @param quarantineFiles      number of quarantined files, previous sessions' included
     * @param quarantineBytes      bytes of quarantined files; outside {@code max-size-mb} (ADR-0008)
     * @param oldestHeldAgeSeconds age of the oldest batch holding the cursor back, 0 when none
     */
    public record SpillGaugeSources(Supplier<Number> pendingFiles,
                                    Supplier<Number> pendingBytes,
                                    Supplier<Number> tempFileBytes,
                                    Supplier<Number> quarantineFiles,
                                    Supplier<Number> quarantineBytes,
                                    Supplier<Number> oldestHeldAgeSeconds) {
        public SpillGaugeSources {
            Objects.requireNonNull(pendingFiles, "pendingFiles must not be null");
            Objects.requireNonNull(pendingBytes, "pendingBytes must not be null");
            Objects.requireNonNull(tempFileBytes, "tempFileBytes must not be null");
            Objects.requireNonNull(quarantineFiles, "quarantineFiles must not be null");
            Objects.requireNonNull(quarantineBytes, "quarantineBytes must not be null");
            Objects.requireNonNull(oldestHeldAgeSeconds, "oldestHeldAgeSeconds must not be null");
        }
    }

    /**
     * Registers the full meter set of one exporter's spill buffer: the gauges of
     * {@link #registerSpillGauges(String, String, String, Supplier, Supplier, Supplier)} plus
     * quarantine and cursor-hold gauges, and seeds its replay-failure and quarantine counters.
     *
     * <p><b>Why the counters are seeded here.</b> The alerts that watch a hopeless batch must not
     * depend on it having happened once already: a lazily registered counter has no series until
     * the first event, and {@code rate()} over a missing series is empty rather than zero — which is
     * how {@code OnecLogSpillReplayFailure} went blind after a restart (#112).
     *
     * <p><b>Why the age gauge.</b> It is the one signal that neither another buffer's replay nor a
     * missing first sample can silence: a batch that holds the cursor ages whatever else happens.
     *
     * @param destination      storage backend name
     * @param exporterName     exporter (database) name; guarded against cardinality blow-up
     * @param storageQualifier per-exporter discriminator; null or blank becomes {@value #NO_QUALIFIER}
     * @param sources          where each gauge reads from
     */
    public void registerSpillGauges(String destination, String exporterName,
                                     @Nullable String storageQualifier,
                                     SpillGaugeSources sources) {
        registerSpillMeters(destination, exporterName, storageQualifier,
                key -> List.of(
                        pendingFilesGauge(key, sources.pendingFiles()),
                        pendingBytesGauge(key, sources.pendingBytes()),
                        tempFileBytesGauge(key, sources.tempFileBytes()),
                        storageGauge("onec.log.spill.quarantine.files",
                                "Number of quarantined spill files awaiting the operator",
                                key, sources.quarantineFiles()),
                        storageGauge("onec.log.spill.quarantine.bytes",
                                "Bytes of quarantined spill files; outside max-size-mb",
                                key, sources.quarantineBytes()),
                        storageGauge("onec.log.spill.oldest.held.age",
                                "Age of the oldest spilled batch holding the cursor back; 0 when none",
                                "seconds", key, sources.oldestHeldAgeSeconds())));
        ExporterStorageKey key = exporterStorageKey(destination, exporterName, storageQualifier);
        spillReplayFailureCounters.computeIfAbsent(key, this::spillReplayFailureCounter);
        spillQuarantinedCounters.computeIfAbsent(key, this::spillQuarantinedCounter);
    }

    /**
     * Records one failed replay of a spill file, counted or not (#112).
     *
     * @param destination      storage backend name
     * @param exporterName     exporter (database) name; null becomes {@value #UNKNOWN_EXPORTER}
     * @param storageQualifier per-exporter discriminator; null or blank becomes {@value #NO_QUALIFIER}
     */
    public void recordSpillReplayFailure(String destination, @Nullable String exporterName,
                                         @Nullable String storageQualifier) {
        spillReplayFailureCounters.computeIfAbsent(
                exporterStorageKey(destination, exporterName, storageQualifier),
                this::spillReplayFailureCounter).increment();
    }

    /**
     * Records events of a batch this session sent to quarantine (ADR-0008).
     *
     * @param destination      storage backend name
     * @param exporterName     exporter (database) name; null becomes {@value #UNKNOWN_EXPORTER}
     * @param storageQualifier per-exporter discriminator; null or blank becomes {@value #NO_QUALIFIER}
     * @param count            events in the quarantined batch; ignored if {@code <= 0}
     */
    public void recordSpillQuarantined(String destination, @Nullable String exporterName,
                                       @Nullable String storageQualifier, int count) {
        if (count <= 0) {
            return;
        }
        spillQuarantinedCounters.computeIfAbsent(
                exporterStorageKey(destination, exporterName, storageQualifier),
                this::spillQuarantinedCounter).increment(count);
    }

    /**
     * Registers the gauge of batches whose confirmation waits on an earlier, unconfirmed one.
     *
     * <p>Rebound per session, like the spill gauges: the tracker is created per export session, and a
     * first-wins registration would keep the first session's dead tracker on scrape. Grows while a
     * spilled batch holds the cursor; quarantine is what bounds it (ADR-0008).
     *
     * @param destination      storage backend name
     * @param exporterName     exporter (database) name; guarded against cardinality blow-up
     * @param storageQualifier per-exporter discriminator; null or blank becomes {@value #NO_QUALIFIER}
     * @param pending          supplier of the tracker's pending count
     */
    public void registerCursorPendingGauge(String destination, String exporterName,
                                           @Nullable String storageQualifier, Supplier<Number> pending) {
        ExporterStorageKey key = exporterStorageKey(destination, exporterName, storageQualifier);
        cursorPendingGauges.compute(key, (_, previous) -> {
            removeMeter(previous);
            return storageGauge("onec.log.cursor.pending.batches",
                    "Confirmed batches waiting on an earlier unconfirmed one before the cursor can advance",
                    key, pending);
        });
    }

    /**
     * Ends an exporter session's hold on the circuit breaker meters it was bound to. Idempotent.
     */
    public interface CircuitBreakerBinding extends AutoCloseable {

        /**
         * Unbinds the session's breaker: it stops reporting to the meters, and the state gauge lets go of it
         * unless a newer session of the same exporter has taken the gauge over.
         */
        @Override
        void close();
    }

    /**
     * Publishes the circuit breaker of an exporter session's storage under the exporter's tags,
     * {@code {name, destination, exporter, qualifier}}, until the returned binding is closed.
     *
     * <p><b>Why the session and not the storage.</b> The breaker's {@code name} is the backend type, so
     * meters a storage registered under it were shared by every storage of that type: the state gauge
     * read the first of them, and closing any one took the series down for all (#115). The storage does
     * not know its exporter — in the property mode not even its qualifier, and that one cannot be passed
     * in, since it keys the Elasticsearch/OpenSearch cursor document — while the session always does.
     * ADR-0011.
     *
     * <p><b>One set of meters per exporter, not per session.</b> The meters stay registered from the first
     * binding until {@link #unregisterExporter(String, String)}; a session only binds its breaker to them.
     * The counters therefore keep counting across session restarts, and the state gauge reads
     * {@link Double#NaN} between sessions — in the pause before a retry after a session failed — when there
     * is no breaker to read. A path waiting for a work-admission slot still has its session: the session
     * takes the slot lazily, once its breaker is bound, so the gauge reads that breaker meanwhile.
     *
     * <p><b>The newest session wins.</b> A session's writer is closed with a budget, so the next session of
     * the same exporter may bind before the previous one has let go. Binding takes the gauge over; the
     * previous session's binding, closed later, then leaves it alone. Calls the previous breaker still
     * makes before its binding closes are counted too: they are this exporter's calls — as long as the newest
     * breaker has the same name. The name tags every meter, so a breaker of another name has the meters
     * registered anew under it: the previous ones are removed, and the previous breaker, still running, is no
     * longer counted. The built-in storages name their breaker after the backend type, the same for every
     * session of an exporter; a custom storage might not.
     *
     * <p>Past the {@code max-tracked-exporters} limit the exporter is tagged {@value #OVERFLOW_EXPORTER}
     * with its own qualifier, as the spill gauges are, so two such exporters still do not share a series;
     * and, like those, its meters stay for the life of the process.
     *
     * @param destination      storage backend name
     * @param exporterName     exporter (database) name, guarded against cardinality blow-up; null becomes
     *                         {@value #UNKNOWN_EXPORTER}
     * @param storageQualifier the exporter's storage qualifier; null or blank becomes {@value #NO_QUALIFIER}
     * @param breaker          the circuit breaker of this session's storage
     * @return the binding; close it when the session ends
     */
    public CircuitBreakerBinding bindCircuitBreaker(String destination, @Nullable String exporterName,
                                                    @Nullable String storageQualifier, CircuitBreaker breaker) {
        Objects.requireNonNull(destination, "destination must not be null");
        Objects.requireNonNull(breaker, "breaker must not be null");
        ExporterStorageKey key = exporterStorageKey(destination, exporterName, storageQualifier);
        BreakerSlot slot = circuitBreakers.compute(key, (_, previous) -> {
            BreakerSlot current = previous;
            if (current == null || !current.name().equals(breaker.getName())) {
                if (current != null) {
                    current.retire();
                }
                current = BreakerSlot.register(registry, breaker.getName(), key.tags());
            }
            current.bind(breaker);
            return current;
        });
        return () -> slot.release(breaker);
    }

    /**
     * The meters of one exporter's storage breaker and the breakers of the sessions bound to them.
     *
     * <p>The state gauge reads the breaker of the newest session; the counters are fed by every bound
     * breaker until its own session releases it or the slot is retired — by {@code unregisterExporter}, or
     * by a breaker of another name taking the exporter over.
     */
    private static final class BreakerSlot {

        private final String name;
        /** The breaker of the session holding the gauge; null between sessions. */
        private final AtomicReference<CircuitBreaker> bound;
        private final CircuitBreakerMeters meters;

        private BreakerSlot(String name, AtomicReference<CircuitBreaker> bound, CircuitBreakerMeters meters) {
            this.name = name;
            this.bound = bound;
            this.meters = meters;
        }

        /** Registers the meters of a breaker named {@code name}, tagged {@code tags} besides. */
        static BreakerSlot register(MeterRegistry registry, String name, Tags tags) {
            AtomicReference<CircuitBreaker> bound = new AtomicReference<>();
            CircuitBreakerMeters meters = new CircuitBreakerMeters(registry, name, tags, () -> {
                CircuitBreaker breaker = bound.get();
                return breaker == null ? Double.NaN : breaker.getState().ordinal();
            });
            return new BreakerSlot(name, bound, meters);
        }

        /** The breaker name the meters are tagged with. */
        String name() {
            return name;
        }

        /** Hands the state gauge to {@code breaker} and has it report to the meters. */
        void bind(CircuitBreaker breaker) {
            bound.set(breaker);
            breaker.setMetricsListener(meters);
        }

        /**
         * Ends the hold of {@code breaker}'s session: the breaker stops reporting, and the gauge lets go of it
         * unless a newer session has taken the gauge over.
         */
        void release(CircuitBreaker breaker) {
            breaker.setMetricsListener(null);
            bound.compareAndSet(breaker, null);
        }

        /** Releases the breaker holding the gauge, if any, and removes the meters. */
        void retire() {
            CircuitBreaker holder = bound.get();
            if (holder != null) {
                release(holder);
            }
            meters.remove();
        }
    }

    private ExporterStorageKey exporterStorageKey(String destination, @Nullable String exporterName,
                                                  @Nullable String storageQualifier) {
        return new ExporterStorageKey(destination,
                guardCardinality(exporterName != null ? exporterName : UNKNOWN_EXPORTER),
                normalizeQualifier(storageQualifier));
    }

    private Counter spillReplayFailureCounter(ExporterStorageKey key) {
        return storageCounter("onec.log.spill.replay.failures",
                "Failed replays of spill files, counted towards quarantine or not", key);
    }

    private Counter spillQuarantinedCounter(ExporterStorageKey key) {
        return storageCounter("onec.log.events.spill.quarantined",
                "Events of quarantined spill batches whose move released the cursor", key);
    }

    /** Rebinds one buffer's gauge set, dropping whatever the previous session registered. */
    private void registerSpillMeters(String destination, String exporterName,
                                     @Nullable String storageQualifier,
                                     Function<ExporterStorageKey, List<Gauge>> gauges) {
        ExporterStorageKey key = exporterStorageKey(destination, exporterName, storageQualifier);
        spillGauges.compute(key, (_, previous) -> {
            if (previous != null) {
                previous.forEach(this::removeMeter);
            }
            return gauges.apply(key);
        });
    }

    private Gauge pendingFilesGauge(ExporterStorageKey key, Supplier<Number> supplier) {
        return storageGauge("onec.log.spill.pending.files", "Number of pending spill files",
                key, supplier);
    }

    private Gauge pendingBytesGauge(ExporterStorageKey key, Supplier<Number> supplier) {
        return storageGauge("onec.log.spill.pending.bytes",
                "Total size of pending spill files in bytes", key, supplier);
    }

    private Gauge tempFileBytesGauge(ExporterStorageKey key, Supplier<Number> supplier) {
        return storageGauge("onec.log.spill.temp.bytes",
                "Bytes held by spill temp files: writes in flight and files orphaned by a process death",
                key, supplier);
    }

    /**
     * @deprecated since 2.9.0 — a spill buffer belongs to one exporter, not to a backend type. Use
     * {@link #registerSpillGauges(String, String, String, Supplier, Supplier)}; this overload registers
     * under the sentinels {@value #UNKNOWN_EXPORTER}/{@value #NO_QUALIFIER} so that the tag set of the
     * metric stays uniform (Prometheus rejects the same metric name with differing label sets).
     */
    @Deprecated(since = "2.9.0", forRemoval = true)
    public void registerSpillGauges(String destination,
                                     Supplier<Number> pendingFilesGauge,
                                     Supplier<Number> pendingBytesGauge) {
        registerSpillGauges(destination, UNKNOWN_EXPORTER, null, pendingFilesGauge, pendingBytesGauge);
    }

    private Gauge storageGauge(String name, String description, ExporterStorageKey key,
                               Supplier<Number> supplier) {
        return storageGauge(name, description, null, key, supplier);
    }

    private Gauge storageGauge(String name, String description, @Nullable String baseUnit,
                               ExporterStorageKey key, Supplier<Number> supplier) {
        return Gauge.builder(name, supplier)
                .description(description)
                .baseUnit(baseUnit)
                .tags(key.tags())
                .register(registry);
    }

    private Counter storageCounter(String name, String description, ExporterStorageKey key) {
        return Counter.builder(name)
                .description(description)
                .tags(key.tags())
                .register(registry);
    }

    private String guardCardinality(String exporterName) {
        if (trackedExporters.contains(exporterName)) {
            return exporterName;
        }
        if (trackedExporters.size() < maxTrackedExporters) {
            trackedExporters.add(exporterName);
            return exporterName;
        }
        if (cardinalityWarned.compareAndSet(false, true)) {
            logger.warn("Exporter metrics cardinality limit reached ({}). "
                    + "New exporters will be aggregated under '{}'",
                    maxTrackedExporters, OVERFLOW_EXPORTER);
        }
        return OVERFLOW_EXPORTER;
    }

    /**
     * Removes all per-exporter meters and cached counters for a decommissioned exporter.
     *
     * <p>Safe to call multiple times. The aggregated {@link #OVERFLOW_EXPORTER} bucket is
     * never removed so previously-overflowed metrics remain visible.
     *
     * <p><strong>Known limitation, concurrency:</strong> removal is not atomic against the
     * recording paths, and never was. A record call racing with this method may create an entry
     * after that map has been swept — leaving a meter behind and the name in
     * {@link #trackedExporters} — or, where namesakes share one meter, may publish its key just
     * after the "is anyone else still pointing at this meter" check said no, in which case the
     * shared series is unregistered while an owner is live and does not come back on its own. Both
     * need a decommission to land inside the few instructions of another exporter's first record
     * of that meter; every meter a live exporter owns is seeded when it is initialised, so the
     * window is a first record, not any record. Closing it properly means serialising the write
     * path against decommission, which is not worth its cost here.
     *
     * <p>This overload identifies no particular exporter, so it removes only the meters registered
     * without a qualifier ({@value #NO_QUALIFIER}); everything a qualified registration created
     * needs the two-argument overload. That is the price of not passing a qualifier, and it is not
     * a shortcut worth taking among namesakes: an unqualified series cannot be attributed, and
     * sweeping them up "for completeness" is precisely the cross-removal
     * {@link #unregisterExporter(String, String)} exists to avoid.
     *
     * @param exporterName the exporter name (database name) being decommissioned
     */
    public void unregisterExporter(String exporterName) {
        unregisterExporter(exporterName, null);
    }

    /**
     * Removes all per-exporter meters, including the spill gauges of the exporter's own buffer and the
     * meters of its storage's circuit breaker.
     *
     * <p>Every per-exporter map is keyed by {@code (destination, exporter, qualifier)}: the
     * {@code exporter} tag is the database name, shared by every exporter of that database, so
     * matching on it alone would take down the sibling's series (the class of bug #53 fixed, moved
     * into the registry; issue #62 for the remaining maps). The qualifier identifies the exporter;
     * the destination is not needed here — one exporter has exactly one of each meter, so every
     * entry with this {@code (exporter, qualifier)} is its own regardless of backend.
     *
     * <p><b>A removed key does not always mean a removed meter.</b> Where the tag set cannot tell
     * namesakes apart — {@code {exporter}} for {@code queue.blocked} and {@code export.batch.size},
     * or two namesakes into the same {@code destination} — Micrometer hands both owners the same
     * meter. Unregistering therefore drops this owner's key and unregisters the meter only once no
     * surviving key still points at it; without that check the survivor would silently lose its
     * series, which is the very symptom being fixed. For the queue gauges the same check lives in
     * {@link #syncQueueGauges}: their single registered pair reads whichever owners the map still
     * holds, and is dropped only once none is left (see
     * {@link #registerQueueGauge(String, String, Supplier, Supplier)}).
     *
     * <p>Entries carrying {@value #NO_QUALIFIER} are matched only when this call itself passes no
     * qualifier — they are <em>not</em> swept up as a bonus by a qualified call. Such an entry is
     * not necessarily ours: {@code ExporterStorageKey} includes the destination, so {@code (clickhouse,
     * db, _none)} and {@code (loki, db, _none)} coexist, and they are produced by the one- and
     * two-argument {@code createStorage} of {@code SpillStorageFactoryDecorator} (and its
     * deprecated {@code createStorages} fan-out), which register under the caller's real database
     * name. Removing them "just in case" would therefore take down a neighbour's series — exactly
     * the failure this method exists to avoid. (The deprecated {@code registerSpillGauges(String,
     * Supplier, Supplier)} overload is a different case: it registers under
     * {@value #UNKNOWN_EXPORTER}, so it never matches a real exporter name at all.) Those
     * unqualified paths have no production caller — the manager always goes through the
     * three-argument {@code createStorage} with a computed qualifier — so a qualified call has
     * nothing of its own left behind.
     *
     * <p>Every step is keyed and idempotent, so a repeated call for the same name finds nothing
     * rather than returning early on a name-level guard — that guard used to leave the spill gauges
     * registered for the life of the process on the second call, holding the closed
     * {@code DiskSpillWriter} through the supplier's strong reference. The name leaves
     * {@link #trackedExporters} only once no map still holds an entry for it (see
     * {@code releaseTrackedExporter}).
     *
     * @param exporterName     the exporter name (database name) being decommissioned
     * @param storageQualifier the exporter's storage qualifier ({@code ExporterKey#storageQualifier()});
     *                         {@code null} or blank means the meters were registered under
     *                         {@value #NO_QUALIFIER}
     */
    public void unregisterExporter(String exporterName, @Nullable String storageQualifier) {
        if (exporterName == null || OVERFLOW_EXPORTER.equals(exporterName)) {
            return;
        }
        String qualifier = normalizeQualifier(storageQualifier);
        removeStorageMeters(exporterName, qualifier);
        Predicate<ExporterMeterKey> owned = key -> key.ownedBy(exporterName, qualifier);
        removeOwnedMeters(counters, owned);
        removeOwnedMeters(timers, owned);
        removeOwnedMeters(lostCounters, owned);
        removeOwnedMeters(spilledExportCounters, owned);
        removeOwnedMeters(queueBlockedCounters, owned);
        removeOwnedMeters(batchSizeSummaries, owned);
        removeOwnedMeters(discardedCounters, key -> key.ownedBy(exporterName, qualifier));
        queueGaugeLock.lock();
        try {
            queueGauges.remove(ExporterMeterKey.ofExporter(exporterName, qualifier));
            syncQueueGauges(exporterName);
        } finally {
            queueGaugeLock.unlock();
        }
        releaseTrackedExporter(exporterName);
    }

    /**
     * Drops the entries whose key is {@code owned} and unregisters each meter that no surviving entry
     * of the same map still points at — see the note on shared meters in
     * {@link #unregisterExporter(String, String)}.
     */
    private <K, M extends Meter> void removeOwnedMeters(ConcurrentMap<K, M> meters, Predicate<K> owned) {
        removeOwnedEntries(meters, owned).stream()
                .filter(meter -> !meters.containsValue(meter))
                .forEach(this::removeMeter);
    }

    /**
     * Removes the entries whose key is {@code owned} and returns what they held.
     *
     * <p>Collect, then remove: a predicate with a side effect would record meters for entries whose
     * removal a concurrent replacement made moot ({@code Collection#removeIf} forbids it for exactly
     * this reason).
     */
    private static <K, V> List<V> removeOwnedEntries(ConcurrentMap<K, V> entries, Predicate<K> owned) {
        List<K> keys = entries.keySet().stream().filter(owned).toList();
        List<V> removed = new ArrayList<>();
        for (K key : keys) {
            V value = entries.remove(key);
            if (value != null) {
                removed.add(value);
            }
        }
        return removed;
    }

    /**
     * Frees the name from the cardinality budget once its last namesake is gone.
     *
     * <p>{@code trackedExporters} counts exporter <em>names</em> — that is what
     * {@code onec.log.metrics.tracked.exporters} and the {@code max-tracked-exporters} limit are
     * about — so a name serving two exporters must not be released when the first one stops, or the
     * survivor's next record would re-add it and the guard would be counting stopped exporters.
     */
    private void releaseTrackedExporter(String exporterName) {
        boolean stillServed = hasEntryFor(counters, exporterName)
                || hasEntryFor(timers, exporterName)
                || hasEntryFor(lostCounters, exporterName)
                || hasEntryFor(spilledExportCounters, exporterName)
                || hasEntryFor(queueBlockedCounters, exporterName)
                || hasEntryFor(batchSizeSummaries, exporterName)
                || hasEntryFor(queueGauges, exporterName)
                || hasEntryFor(spillGauges, exporterName)
                || hasEntryFor(circuitBreakers, exporterName)
                || hasEntryFor(discardedCounters, exporterName);
        if (!stillServed) {
            trackedExporters.remove(exporterName);
        }
    }

    private static boolean hasEntryFor(ConcurrentMap<? extends ExporterScopedKey, ?> meters, String exporterName) {
        return meters.keySet().stream().anyMatch(key -> exporterName.equals(key.exporter()));
    }

    /** A key of a per-exporter map: {@link #releaseTrackedExporter} asks each whose series it holds. */
    private interface ExporterScopedKey {

        /** The exporter (database) name the key's series are tagged with; null for a destination-only series. */
        @Nullable String exporter();
    }

    /**
     * Drops the per-storage entries, keyed by {@link ExporterStorageKey}, owned by
     * {@code (exporterName, qualifier)} and unregisters what each of them held: no two such entries
     * share a meter. Idempotent: an entry goes with its meters, so a second call finds nothing.
     */
    private void removeStorageMeters(String exporterName, String qualifier) {
        Predicate<ExporterStorageKey> owned = key -> key.ownedBy(exporterName, qualifier);
        removeOwnedEntries(spillGauges, owned).forEach(gauges -> gauges.forEach(this::removeMeter));
        removeOwnedEntries(spillReplayFailureCounters, owned).forEach(this::removeMeter);
        removeOwnedEntries(spillQuarantinedCounters, owned).forEach(this::removeMeter);
        removeOwnedEntries(cursorPendingGauges, owned).forEach(this::removeMeter);
        removeOwnedEntries(circuitBreakers, owned).forEach(BreakerSlot::retire);
    }

    private void removeMeter(@Nullable Meter meter) {
        if (meter != null) {
            registry.remove(meter);
        }
    }

}
