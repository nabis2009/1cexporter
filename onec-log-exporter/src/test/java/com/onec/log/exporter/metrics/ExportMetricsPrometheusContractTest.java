package com.onec.log.exporter.metrics;

import com.onec.log.exporter.circuitbreaker.CircuitBreaker;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract between {@link ExportMetrics} and the Prometheus rules that read it.
 *
 * <p><b>Consumer of this contract:</b> {@code dev/prometheus/rules-onec-log.yml} and
 * {@code dev/prometheus/recording-onec-log.yml}. Their expressions join series by label, so a label
 * set is part of those rules' input, not an implementation detail of this class. That file carries
 * a pointer back here.
 *
 * <p><b>Why this test exists.</b> {@code dev/prometheus/tests/*_test.yml} pin the rules against
 * <em>hand-written</em> input series, so promtool checks the rules against themselves and stays
 * green when the Java side drifts. Worse, the {@code lint-prometheus-rules} job only runs on
 * {@code changes: [dev/prometheus/**, .gitlab-ci.yml]}, so a commit touching only Java never
 * triggers it. That is how the spill gauges gained {@code exporter}+{@code qualifier} without a
 * single red build, and how {@code OnecLogThreadStarvation} and {@code OnecLogSpillReplaySlow}
 * ended up matching nothing. This test closes that loop from the Java side.
 *
 * <p><b>Why the exposition text and not {@code Meter.Id}.</b> The rules read
 * {@code /actuator/prometheus}, and the naming/suffix/percentile translation happens on the way
 * out. Asserting on the Micrometer model would test the wrong side of that translation — and
 * Micrometer does not police label sets for us: with two differing tag sets under one meter name it
 * neither throws nor silences the second, it exposes both (verified on micrometer 1.17 /
 * prometheus-metrics 1.5), and a {@code sum by (exporter)} in a rule then silently drops one.
 *
 * <p><b>Scope.</b> Every metric name in {@link ExportMetrics} read by {@code rules-onec-log.yml}
 * or {@code recording-onec-log.yml} — including the circuit breaker meters (#115), the loss and
 * discard counters (#126), the rejected counter (#131), the cursor failures counter (#146), and
 * {@code events_spilled_total}, {@code metrics_tracked_exporters}, and
 * {@code spill_buffer_full_total} (#70).
 *
 * <p><b>If you are here because this test went red:</b> it pins today's decision, not a law. Under
 * issue #63, {@code onec.log.spill.replay.duration} and {@code onec.log.export.batch.size} stay
 * summaries with client-side quantiles ({@code 0.5/0.95/0.99}) and no {@code _bucket} series to keep
 * Prometheus cardinality bounded; if a metric ever moves to a histogram, update the test below
 * together with {@code OnecLogSpillReplaySlow} and {@code exporter-performance.json}.
 *
 * @see <a href="file:../../../../../../../../dev/prometheus/rules-onec-log.yml">rules-onec-log.yml</a>
 */
@DisplayName("ExportMetrics — контракт наборов меток с правилами Prometheus")
class ExportMetricsPrometheusContractTest {

    /**
     * The qualifier every production call carries ({@code ExporterKey#storageQualifier()}). The
     * contract is asserted on the qualified overloads on purpose: those are what
     * {@code EventLogExporter} calls, and a tag added to only that branch would otherwise slip
     * past.
     */
    private static final String QUALIFIER = "a1b2c3d4e5f60718";

    private PrometheusMeterRegistry registry;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        metrics = new ExportMetrics(registry);
    }

    @Test
    @DisplayName("onec_log_queue_blocked_total несёт ровно {exporter} — читает OnecLogThreadStarvation")
    void queueBlockedCarriesExporterOnly() {
        metrics.recordQueueBlocked("db", QUALIFIER);

        assertLabelSets("onec_log_queue_blocked_total", Set.of("exporter"));
    }

    @Test
    @DisplayName("onec_log_queue_size несёт ровно {exporter} — читает recording-правило queue utilization")
    void queueSizeCarriesExporterOnly() {
        AtomicLong size = new AtomicLong(7);
        metrics.registerQueueGauge("db", QUALIFIER, size::get, () -> 100);

        assertLabelSets("onec_log_queue_size", Set.of("exporter"));
    }

    @Test
    @DisplayName("onec_log_events_exported_total и onec_log_export_duration_seconds несут ровно {destination, exporter} (#132)")
    void eventsExportedAndDurationCarryDestinationAndExporter() {
        metrics.recordExport("clickhouse", "db", QUALIFIER, 10, 5L);

        assertLabelSets("onec_log_events_exported_total", Set.of("destination", "exporter"));
        assertLabelSets("onec_log_export_duration_seconds_count", Set.of("destination", "exporter"));
        assertLabelSets("onec_log_export_duration_seconds_sum", Set.of("destination", "exporter"));
        assertLabelSets("onec_log_export_duration_seconds_max", Set.of("destination", "exporter"));
        assertFalse(seriesNames(registry.scrape()).contains("onec_log_export_duration_seconds_bucket"),
                "export_duration не публикует гистограмму _bucket");
    }

    /**
     * {@code OnecLogCursorFailures} reads {@code onec_log_cursor_failures_total{destination}} (#146).
     * Asserted from registration: {@link ExportMetrics#initializeForExporter} pre-seeds it at zero
     * for its destination so {@code increase()} sees even the first cursor failure without needing
     * a "young series" branch.
     */
    @Test
    @DisplayName("onec_log_cursor_failures_total несёт ровно {destination} и пре-сидится нулём с регистрации — читает OnecLogCursorFailures (#146)")
    void cursorFailuresCarriesDestinationOnlyFromRegistration() {
        metrics.initializeForExporter("clickhouse", "db", QUALIFIER);

        assertLabelSets("onec_log_cursor_failures_total", Set.of("destination"));
        assertTrue(sampleLines(registry.scrape()).contains("onec_log_cursor_failures_total{destination=\"clickhouse\"} 0.0"),
                "серия должна быть пре-сидена нулём до первой неудачи курсора");

        metrics.recordCursorFailure("clickhouse");

        assertLabelSets("onec_log_cursor_failures_total", Set.of("destination"));
    }

    @Test
    @DisplayName("onec_log_events_spilled_total несёт ровно {destination} — читает OnecLogSpillStarted (#70)")
    void eventsSpilledCarriesDestinationOnly() {
        metrics.recordSpilled("clickhouse", 10);

        assertLabelSets("onec_log_events_spilled_total", Set.of("destination"));
    }

    @Test
    @DisplayName("onec_log_spill_buffer_full_total несёт ровно {destination} — читает OnecLogSpillBufferFull (#70)")
    void spillBufferFullCarriesDestinationOnly() {
        metrics.recordSpillBufferFull("clickhouse");

        assertLabelSets("onec_log_spill_buffer_full_total", Set.of("destination"));
    }

    @Test
    @DisplayName("onec_log_metrics_tracked_exporters публикуется без тегов — читает OnecLogMetricsCardinalityOverflow (#70)")
    void trackedExportersCarriesNoLabels() {
        metrics.initializeForExporter("clickhouse", "db", QUALIFIER);

        assertLabelSets("onec_log_metrics_tracked_exporters", Set.of());
    }

    /**
     * The loss counter has one owner since #126 — the exporter, which always knows its exporter name —
     * so the spill decorator's former {@code {destination}} series is gone. That no other caller is left
     * is {@code LostAccountingOwnershipTest}'s to enforce; this test pins the label sets the owner
     * produces. Asserted from registration: every {@code reason} of the discard counter exists before
     * its first event, or {@code increase()} would miss that first event.
     */
    @Test
    @DisplayName("onec_log_events_lost_total и _discarded_total несут {destination, exporter}(, reason) с регистрации")
    void lossAndDiscardCarryDestinationAndExporterFromRegistration() {
        metrics.initializeForExporter("clickhouse", "db", QUALIFIER);

        assertLabelSets("onec_log_events_lost_total", Set.of("destination", "exporter"));
        assertLabelSets("onec_log_events_discarded_total", Set.of("destination", "exporter", "reason"));
        assertEquals(Set.of(ExportMetrics.DISCARD_REASON_SHUTDOWN,
                        ExportMetrics.DISCARD_REASON_QUEUE_FULL_ON_CANCEL,
                        ExportMetrics.DISCARD_REASON_IN_FLIGHT,
                        ExportMetrics.DISCARD_REASON_CURSOR_HELD),
                labelValues(registry.scrape(), "onec_log_events_discarded_total", "reason"));

        metrics.recordLostItems("clickhouse", "db", QUALIFIER, 5);
        metrics.recordDiscarded("clickhouse", "db", QUALIFIER, ExportMetrics.DISCARD_REASON_CURSOR_HELD, 5);

        assertLabelSets("onec_log_events_lost_total", Set.of("destination", "exporter"));
        assertLabelSets("onec_log_events_discarded_total", Set.of("destination", "exporter", "reason"));
    }

    /**
     * {@code OnecLogEventsRejected} reads the counter of records the OTLP collector accepted in a request and
     * then rejected (#131). The storage records it and knows no exporter, so the series is per backend.
     * Asserted from registration: the exporter seeds it at zero for its destination, and a counter that
     * appears on its first increment is one {@code increase()} never sees.
     */
    @Test
    @DisplayName("onec_log_events_rejected_total несёт ровно {destination} с регистрации — читает OnecLogEventsRejected")
    void rejectedCarriesDestinationOnlyFromRegistration() {
        metrics.initializeForExporter("alloy", "db", QUALIFIER);

        assertLabelSets("onec_log_events_rejected_total", Set.of("destination"));

        metrics.recordRejected("alloy", 3);

        assertLabelSets("onec_log_events_rejected_total", Set.of("destination"));
    }

    @Test
    @DisplayName("спилловые gauge несут ровно {destination, exporter, qualifier} — на буфер, не на бэкенд")
    void spillGaugesCarryDestinationExporterQualifier() {
        metrics.registerSpillGauges("clickhouse", "db", QUALIFIER, () -> 3, () -> 4096);

        Set<String> expected = Set.of("destination", "exporter", "qualifier");
        assertLabelSets("onec_log_spill_pending_files", expected);
        assertLabelSets("onec_log_spill_pending_bytes", expected);
    }

    /**
     * {@code OnecLogSpillReplayFailure} reads the age gauge, {@code OnecLogSpillQuarantined} the
     * quarantine gauge (#112). Asserted right after registration, before any event: a series that
     * appears only on the first failure is how the previous form of the replay alert went blind after
     * a restart.
     */
    @Test
    @DisplayName("метры карантина и удержания несут {destination, exporter, qualifier} и есть с регистрации")
    void quarantineMetersCarryBufferLabelsFromRegistration() {
        metrics.registerSpillGauges("clickhouse", "db", QUALIFIER, new ExportMetrics.SpillGaugeSources(
                () -> 0, () -> 0, () -> 0, () -> 1, () -> 2048, () -> 1800.0));
        metrics.registerCursorPendingGauge("clickhouse", "db", QUALIFIER, () -> 0);

        Set<String> expected = Set.of("destination", "exporter", "qualifier");
        assertLabelSets("onec_log_spill_quarantine_files", expected);
        assertLabelSets("onec_log_spill_quarantine_bytes", expected);
        assertLabelSets("onec_log_spill_oldest_held_age_seconds", expected);
        assertLabelSets("onec_log_spill_replay_failures_total", expected);
        assertLabelSets("onec_log_events_spill_quarantined_total", expected);
        assertLabelSets("onec_log_cursor_pending_batches", expected);
    }

    @Test
    @DisplayName("onec_log_events_spill_replayed_total несёт ровно {destination} — на бэкенд, как исторически")
    void spillReplayedCarriesDestinationOnly() {
        metrics.recordSpillReplayed("clickhouse", 12);

        assertLabelSets("onec_log_events_spill_replayed_total", Set.of("destination"));
    }

    @Test
    @DisplayName("onec_log_spill_size_unconfirmed_total несёт ровно {destination} — его печатает OnecLogSpillSizeUnconfirmed")
    void spillSizeUnconfirmedCarriesDestinationOnly() {
        metrics.recordSpillSizeUnconfirmed("clickhouse");

        assertLabelSets("onec_log_spill_size_unconfirmed_total", Set.of("destination"));
    }

    /**
     * {@code OnecLogSpillReplaySlow} reads {@code onec_log_spill_replay_duration_seconds{quantile="0.95"}}.
     * That series exists only while the timer publishes client-side percentiles and no histogram:
     * dropping {@code publishPercentiles} removes the quantile series, and adding
     * {@code publishPercentileHistogram} adds {@code _bucket} series that would make
     * {@code histogram_quantile} the right expression instead. Either change makes the alert wrong,
     * so both are pinned here.
     */
    @Test
    @DisplayName("onec.log.spill.replay.duration публикуется как summary: есть quantile/_count/_sum, нет _bucket")
    void spillReplayDurationStaysASummary() {
        metrics.recordSpillReplayDuration("clickhouse", 7_000L);

        String scrape = registry.scrape();
        String base = "onec_log_spill_replay_duration_seconds";

        assertLabelSets(base, Set.of("destination", "quantile"));
        assertEquals(Set.of("0.5", "0.95", "0.99"), labelValues(scrape, base, "quantile"),
                "клиентские перцентили таймера реплея: без них OnecLogSpillReplaySlow не матчит ничего");
        assertFalse(seriesNames(scrape).isEmpty(), "экспозиция пуста — тест ничего не проверил");
        assertTrue(seriesNames(scrape).contains(base + "_count"), "у summary должна быть серия _count");
        assertTrue(seriesNames(scrape).contains(base + "_sum"), "у summary должна быть серия _sum");
        assertFalse(seriesNames(scrape).contains(base + "_bucket"),
                "появились _bucket: таймер стал гистограммой — OnecLogSpillReplaySlow и "
                        + "exporter-performance.json надо переписать на histogram_quantile (см. #63)");
    }

    @Test
    @DisplayName("onec.log.export.batch.size публикуется как summary: есть quantile/_count/_sum, нет _bucket (#63)")
    void exportBatchSizeStaysASummary() {
        metrics.recordBatchSize("db", QUALIFIER, 250);

        String scrape = registry.scrape();
        String base = "onec_log_export_batch_size";

        assertLabelSets(base, Set.of("exporter", "quantile"));
        assertEquals(Set.of("0.5", "0.95", "0.99"), labelValues(scrape, base, "quantile"),
                "клиентские перцентили размера батча: их читает exporter-performance.json (#63)");
        assertTrue(seriesNames(scrape).contains(base + "_count"), "у summary должна быть серия _count");
        assertTrue(seriesNames(scrape).contains(base + "_sum"), "у summary должна быть серия _sum");
        assertFalse(seriesNames(scrape).contains(base + "_bucket"),
                "появились _bucket: summary стал гистограммой — обновить exporter-performance.json (см. #63)");
    }

    /**
     * {@code OnecLogCircuitBreakerRejecting} reads {@code calls_total{outcome="rejected"}} per exporter and
     * tells a storage's breaker from a query service's by the {@code exporter} label. A storage's breaker is
     * published by the exporter session under the spill gauges' labels plus {@code name} (#115, ADR-0011);
     * a query service's breaker registers its own meters under {@code name} alone. Both sit under one metric
     * name, so both label sets are pinned on one exposition — and asserted before the first call, because a
     * counter that appears on its first increment is one {@code increase()} never sees.
     */
    @Test
    @DisplayName("метры circuit breaker: у хранилища {name, destination, exporter, qualifier}, у запросов {name}")
    void circuitBreakerMetersCarryExporterLabelsForStoragesAndNameForQueries() {
        metrics.bindCircuitBreaker("loki", "db", QUALIFIER, CircuitBreaker.builder("loki-storage").build());
        CircuitBreaker.builder("elasticsearch-query").meterRegistry(registry).build();

        Set<String> storage = Set.of("name", "destination", "exporter", "qualifier");
        Set<String> query = Set.of("name");
        assertLabelSets("onec_log_circuit_breaker_state", storage, query);
        assertLabelSets("onec_log_circuit_breaker_failures_total", storage, query);
        assertLabelSets("onec_log_circuit_breaker_calls_total", plus(storage, "outcome"), plus(query, "outcome"));
        assertLabelSets("onec_log_circuit_breaker_state_transitions_total",
                plus(storage, "from", "to"), plus(query, "from", "to"));
        assertEquals(Set.of("success", "failure", "rejected"),
                labelValues(registry.scrape(), "onec_log_circuit_breaker_calls_total", "outcome"),
                "исходы вызовов — с регистрации, до первого вызова");
    }

    private static Set<String> plus(Set<String> labels, String... more) {
        Set<String> result = new TreeSet<>(labels);
        result.addAll(Set.of(more));
        return result;
    }

    // --- exposition parsing -------------------------------------------------

    /**
     * Asserts that the exposed series of {@code metricName} carry exactly the {@code expected} label key
     * sets, one or several — not "at least", so a tag added on the Java side is caught too.
     */
    @SafeVarargs
    private void assertLabelSets(String metricName, Set<String>... expected) {
        String scrape = registry.scrape();
        Set<Set<String>> actual = labelKeySets(scrape, metricName);
        Set<Set<String>> wanted = new LinkedHashSet<>();
        for (Set<String> set : expected) {
            wanted.add(new TreeSet<>(set));
        }
        assertEquals(wanted, actual,
                () -> "набор меток " + metricName + " разошёлся с правилами в "
                        + "dev/prometheus/rules-onec-log.yml; экспозиция:\n" + scrape);
    }

    /** Label key sets of every sample line whose metric name is exactly {@code metricName}. */
    private static Set<Set<String>> labelKeySets(String scrape, String metricName) {
        Set<Set<String>> result = new LinkedHashSet<>();
        for (String line : sampleLines(scrape)) {
            if (metricName.equals(seriesName(line))) {
                result.add(new TreeSet<>(labels(line).keySet()));
            }
        }
        assertFalse(result.isEmpty(),
                () -> "метрика " + metricName + " отсутствует в экспозиции:\n" + scrape);
        return result;
    }

    private static Set<String> labelValues(String scrape, String metricName, String label) {
        Set<String> values = new TreeSet<>();
        for (String line : sampleLines(scrape)) {
            if (metricName.equals(seriesName(line))) {
                String value = labels(line).get(label);
                if (value != null) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    private static Set<String> seriesNames(String scrape) {
        Set<String> names = new LinkedHashSet<>();
        for (String line : sampleLines(scrape)) {
            names.add(seriesName(line));
        }
        return names;
    }

    private static java.util.List<String> sampleLines(String scrape) {
        return scrape.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .toList();
    }

    /** {@code foo_total{a="1"} 2.0} → {@code foo_total}; {@code foo 2.0} → {@code foo}. */
    private static String seriesName(String line) {
        int brace = line.indexOf('{');
        if (brace >= 0) {
            return line.substring(0, brace);
        }
        int space = line.indexOf(' ');
        return space >= 0 ? line.substring(0, space) : line;
    }

    /**
     * Parses the label block of one sample line. Label values in this exposition are plain
     * identifiers and hex — no escaped quotes to worry about — so splitting on {@code ","} is
     * enough, and an unexpected value would surface as a mismatched key set rather than pass
     * silently.
     */
    private static java.util.Map<String, String> labels(String line) {
        java.util.Map<String, String> labels = new java.util.LinkedHashMap<>();
        int open = line.indexOf('{');
        int close = line.lastIndexOf('}');
        if (open < 0 || close < open) {
            return labels;
        }
        String block = line.substring(open + 1, close);
        if (block.isBlank()) {
            return labels;
        }
        for (String pair : block.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                labels.put(pair.substring(0, eq).trim(),
                        pair.substring(eq + 1).trim().replace("\"", ""));
            }
        }
        return labels;
    }
}
