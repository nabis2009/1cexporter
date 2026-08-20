package com.onec.log.exporter.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.jetbrains.annotations.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public class ExportMetrics {

    private static final Logger logger = LoggerFactory.getLogger(ExportMetrics.class);

    /** Default cardinality limit when none is supplied through the constructor. */
    public static final int DEFAULT_MAX_TRACKED_EXPORTERS = 50;
    private static final String OVERFLOW_EXPORTER = "_overflow";
    private static final String TAG_DESTINATION = "destination";
    private static final String TAG_EXPORTER = "exporter";
    private static final String TAG_SOURCE = "source";
    private static final String TAG_REASON = "reason";

    /** {@code reason} for events dropped from the queue while the pipeline was shutting down. */
    public static final String DISCARD_REASON_SHUTDOWN = "shutdown";
    /** {@code reason} for events the producer could not enqueue because the queue was full on cancel. */
    public static final String DISCARD_REASON_QUEUE_FULL_ON_CANCEL = "queue_full_on_cancel";

    private static final Set<String> DISCARD_REASONS =
            Set.of(DISCARD_REASON_SHUTDOWN, DISCARD_REASON_QUEUE_FULL_ON_CANCEL);

    private final AtomicBoolean cardinalityWarned = new AtomicBoolean(false);
    private final Set<String> trackedExporters = ConcurrentHashMap.newKeySet();
    private final int maxTrackedExporters;

    private final MeterRegistry registry;
    private final ConcurrentMap<String, Counter> counters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Timer> timers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> lostCounters = new ConcurrentHashMap<>();
    // Keyed by destination + exporter + reason — unlike the older maps above, which key on the
    // exporter name alone and therefore collapse one exporter writing to two destinations into a
    // single series. A new meter family has no backwards-compatibility excuse for that.
    private final ConcurrentMap<DiscardKey, Counter> discardedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> readCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Timer> readTimers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> queryCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Timer> queryTimers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> queryErrorCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> cursorFailureCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spilledCounters = new ConcurrentHashMap<>();
    // Keyed by "destination:exporter" — distinct key scheme and meter family from
    // spilledCounters (keyed by destination), kept in a separate map to avoid
    // accidental cross-removal in unregisterExporter().
    private final ConcurrentMap<String, Counter> spilledExportCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillReplayedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillDroppedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillBufferFullCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillDrainTimeoutCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillEvictedTtlCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> spillEvictedSizeCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Timer> spillReplayTimers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> queueBlockedCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, DistributionSummary> batchSizeSummaries = new ConcurrentHashMap<>();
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
        counters.computeIfAbsent(destination, this::createCounter);
        timers.computeIfAbsent(destination, this::createTimer);
        lostCounters.computeIfAbsent(destination, this::createLostCounter);
        DISCARD_REASONS.forEach(reason -> discardedCounter(destination, null, reason));
    }

    public void initializeForExporter(String destination, String exporterName) {
        Objects.requireNonNull(destination, "destination must not be null");
        Objects.requireNonNull(exporterName, "exporterName must not be null");
        String effectiveName = guardCardinality(exporterName);
        counters.computeIfAbsent(effectiveName, _ -> createCounterWithExporter(destination, effectiveName));
        timers.computeIfAbsent(effectiveName, _ -> createTimerWithExporter(destination, effectiveName));
        lostCounters.computeIfAbsent(effectiveName, _ -> createLostCounterWithExporter(destination, effectiveName));
        DISCARD_REASONS.forEach(reason -> discardedCounter(destination, effectiveName, reason));
    }

    public MeterRegistry getRegistry() {
        return registry;
    }

    public static @Nullable MeterRegistry registryOf(@Nullable ExportMetrics metrics) {
        return metrics != null ? metrics.getRegistry() : null;
    }

    public void recordExport(String destination, int count, long durationMs) {
        Counter counter = counters.computeIfAbsent(destination, this::createCounter);
        counter.increment(count);

        Timer timer = timers.computeIfAbsent(destination, this::createTimer);
        timer.record(durationMs, TimeUnit.MILLISECONDS);
    }

    public void recordExport(String destination, String exporterName, int count, long durationMs) {
        String effectiveName = guardCardinality(exporterName);
        Counter counter = counters.computeIfAbsent(effectiveName,
                _ -> createCounterWithExporter(destination, effectiveName));
        counter.increment(count);

        Timer timer = timers.computeIfAbsent(effectiveName,
                _ -> createTimerWithExporter(destination, effectiveName));
        timer.record(durationMs, TimeUnit.MILLISECONDS);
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
     * Records events that will never reach the destination.
     *
     * <p><strong>Restricted:</strong> only {@code EventLogExporter} and
     * {@code FallbackEventLogWriter} may call this (or the tagged overload below). A storage that
     * accounts its own failure double-counts — the exception it raises is normally retriable, so the
     * batch is spilled and replayed rather than lost, and the exporter accounts the outcome anyway.
     * See the ownership contract on {@code EventLogExporter.WriteOutcome}; it is enforced by
     * {@code LostAccountingOwnershipTest}.
     *
     * @param destination storage backend name (low-cardinality)
     * @param count       number of lost events; non-positive values are ignored
     */
    public void recordLostItems(String destination, int count) {
        if (count <= 0) {
            return;
        }

        Counter counter = lostCounters.computeIfAbsent(destination, this::createLostCounter);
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
    public void recordLostItems(String destination, String exporterName, int count) {
        if (count <= 0) {
            return;
        }
        String effectiveName = guardCardinality(exporterName);
        Counter counter = lostCounters.computeIfAbsent(effectiveName,
                _ -> createLostCounterWithExporter(destination, effectiveName));
        counter.increment(count);
    }

    /**
     * Records events dropped before they were ever dispatched to a writer — so the cursor watermark
     * never moved past them and, with a persisted cursor, they are re-read after a restart.
     *
     * <p>Deliberately <em>not</em> {@code events.lost}: counting a restart's queue remainder as loss
     * inflates the very SLO metric this pipeline is judged on, in its most common situation. The
     * caller decides which it is — the exporter accounts a discard only when it can persist its
     * cursor, and a real loss otherwise.
     *
     * <p>Caveat for dashboards: a discard is not a delivery guarantee. If the {@code .lgp} file is
     * rotated away by 1C before the restart, the reader falls back to a fresh position and those
     * events are gone after all.
     *
     * @param destination  storage backend name (low-cardinality)
     * @param exporterName exporter name, or null when the exporter is not named
     * @param reason       one of {@link #DISCARD_REASON_SHUTDOWN},
     *                     {@link #DISCARD_REASON_QUEUE_FULL_ON_CANCEL}
     * @param count        number of discarded events; non-positive values are ignored
     */
    public void recordDiscarded(String destination, @Nullable String exporterName,
                                String reason, int count) {
        if (count <= 0) {
            return;
        }
        String effectiveName = exporterName != null ? guardCardinality(exporterName) : null;
        discardedCounter(destination, effectiveName, reason).increment(count);
    }

    /**
     * Key of {@link #discardedCounters}. A record rather than a concatenated string because exporter
     * names come from user configuration: whichever separator we picked could appear inside a name,
     * collide two keys and make {@link #unregisterExporter(String)} remove a series that belongs to a
     * different exporter.
     */
    private record DiscardKey(String destination, @Nullable String exporter, String reason) {}

    private Counter discardedCounter(String destination, @Nullable String exporterName, String reason) {
        DiscardKey key = new DiscardKey(destination, exporterName, reason);
        return discardedCounters.computeIfAbsent(key, _ -> {
            Counter.Builder builder = Counter.builder("onec.log.events.discarded")
                    .description("Events dropped before dispatch; re-read on restart when the cursor persists")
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
            .description("Total events lost after retry exhaustion")
            .tag(TAG_DESTINATION, destination)
            .register(registry);
    }

    private Counter createLostCounterWithExporter(String destination, String exporterName) {
        return Counter.builder("onec.log.events.lost")
            .description("Total events lost after retry exhaustion")
            .tag(TAG_DESTINATION, destination)
            .tag(TAG_EXPORTER, exporterName)
            .register(registry);
    }

    public void recordRead(String source, int count, long durationMs) {
        Counter counter = readCounters.computeIfAbsent(source, this::createReadCounter);
        counter.increment(count);

        Timer timer = readTimers.computeIfAbsent(source, this::createReadTimer);
        timer.record(durationMs, TimeUnit.MILLISECONDS);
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
        timer.record(durationMs, TimeUnit.MILLISECONDS);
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
     * Records a cursor save failure for the given storage destination.
     *
     * @param destination storage backend name (e.g., "logstash")
     */
    public void recordCursorFailure(String destination) {
        Counter counter = cursorFailureCounters.computeIfAbsent(destination, this::createCursorFailureCounter);
        counter.increment();
    }

    private Counter createCursorFailureCounter(String destination) {
        return Counter.builder("onec.log.cursor.failures")
            .description("Total cursor save failures")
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
    public void recordSpilledExport(String destination, String exporterName, int count) {
        if (count <= 0) {
            return;
        }
        String effectiveName = guardCardinality(exporterName);
        String key = destination + ":" + effectiveName;
        Counter counter = spilledExportCounters.computeIfAbsent(key, _ ->
                Counter.builder("onec.log.events.spilled.exported")
                    .description("Events redirected to spill buffer from the writer pipeline")
                    .tag(TAG_DESTINATION, destination)
                    .tag(TAG_EXPORTER, effectiveName)
                    .register(registry));
        counter.increment(count);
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
     * WARN line instead; the resulting loss, if any, shows up in {@code onec.log.events.lost}.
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
        timer.record(durationMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Records that the producer blocked because the queue was full.
     *
     * @param exporterName exporter name (database name)
     */
    public void recordQueueBlocked(String exporterName) {
        String safeName = guardCardinality(exporterName);
        Counter counter = queueBlockedCounters.computeIfAbsent(safeName, name ->
                Counter.builder("onec.log.queue.blocked")
                    .description("Times producer blocked on full queue")
                    .tag(TAG_EXPORTER, name)
                    .register(registry));
        counter.increment();
    }

    /**
     * Records the actual batch size written to storage.
     *
     * @param exporterName exporter name (database name)
     * @param batchSize    number of events in the batch
     */
    public void recordBatchSize(String exporterName, int batchSize) {
        String safeName = guardCardinality(exporterName);
        DistributionSummary summary = batchSizeSummaries.computeIfAbsent(safeName, name ->
                DistributionSummary.builder("onec.log.export.batch.size")
                    .description("Actual batch size written to storage")
                    .tag(TAG_EXPORTER, name)
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(registry));
        summary.record(batchSize);
    }

    /**
     * Registers gauge metrics for exporter queue monitoring.
     *
     * @param exporterName       exporter name (database name)
     * @param queueSizeGauge     supplier returning the current queue size
     * @param queueCapacityGauge supplier returning the queue capacity
     */
    public void registerQueueGauge(String exporterName,
                                    Supplier<Number> queueSizeGauge,
                                    Supplier<Number> queueCapacityGauge) {
        Gauge.builder("onec.log.queue.size", queueSizeGauge)
                .description("Current queue size")
                .tag(TAG_EXPORTER, exporterName)
                .register(registry);

        Gauge.builder("onec.log.queue.capacity", queueCapacityGauge)
                .description("Queue capacity")
                .tag(TAG_EXPORTER, exporterName)
                .register(registry);
    }

    /**
     * Registers gauge metrics for spill buffer monitoring.
     *
     * @param destination       storage backend name
     * @param pendingFilesGauge supplier returning the number of pending spill files
     * @param pendingBytesGauge supplier returning the total size of pending spill files in bytes
     */
    public void registerSpillGauges(String destination,
                                     Supplier<Number> pendingFilesGauge,
                                     Supplier<Number> pendingBytesGauge) {
        Gauge.builder("onec.log.spill.pending.files", pendingFilesGauge)
                .description("Number of pending spill files")
                .tag(TAG_DESTINATION, destination)
                .register(registry);

        Gauge.builder("onec.log.spill.pending.bytes", pendingBytesGauge)
                .description("Total size of pending spill files in bytes")
                .tag(TAG_DESTINATION, destination)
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
     * <p><strong>Known limitation:</strong> The sequence
     * {@code trackedExporters.remove(exporterName)} → {@code counters.remove(…)} is not
     * atomic. A concurrent {@link #recordSpilledExport} call racing with this method
     * may re-add the exporter to {@link #trackedExporters} and create a new entry in
     * {@code spilledCounters} that will be missed. In practice this requires a
     * decommission to coincide exactly with a spill event — risk is negligible.
     *
     * @param exporterName the exporter name (database name) being decommissioned
     */
    public void unregisterExporter(String exporterName) {
        if (exporterName == null || OVERFLOW_EXPORTER.equals(exporterName)) {
            return;
        }
        if (!trackedExporters.remove(exporterName)) {
            return;
        }
        removeMeter(counters.remove(exporterName));
        removeMeter(timers.remove(exporterName));
        removeMeter(lostCounters.remove(exporterName));
        removeMeter(queueBlockedCounters.remove(exporterName));
        removeMeter(batchSizeSummaries.remove(exporterName));
        // spilledExportCounters use "destination:exporter" keys; remove entries with
        // a matching suffix.
        String suffix = ":" + exporterName;
        spilledExportCounters.entrySet().removeIf(entry -> {
            if (entry.getKey().endsWith(suffix)) {
                removeMeter(entry.getValue());
                return true;
            }
            return false;
        });
        // discardedCounters are keyed by a record, so the exporter is matched exactly — no
        // separator to be confused by a name that happens to contain one.
        discardedCounters.entrySet().removeIf(entry -> {
            if (exporterName.equals(entry.getKey().exporter())) {
                removeMeter(entry.getValue());
                return true;
            }
            return false;
        });
        removeExporterTaggedGauges(exporterName);
    }

    private void removeMeter(io.micrometer.core.instrument.Meter meter) {
        if (meter != null) {
            registry.remove(meter);
        }
    }

    private void removeExporterTaggedGauges(String exporterName) {
        // Queue size/capacity gauges are registered via registerQueueGauge() and tagged
        // by exporter. Remove them by id-search.
        registry.getMeters().stream()
                .filter(m -> exporterName.equals(m.getId().getTag(TAG_EXPORTER)))
                .filter(m -> {
                    String n = m.getId().getName();
                    return n.equals("onec.log.queue.size") || n.equals("onec.log.queue.capacity");
                })
                .toList()
                .forEach(registry::remove);
    }
}
