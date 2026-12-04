package com.onec.log.exporter.metrics;

import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class ExportMetricsTest {

    @Test
    void testDeliveryLagRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordDeliveryLag("clickhouse", Duration.ofSeconds(3));
        metrics.recordDeliveryLag("clickhouse", Duration.ofSeconds(5));

        Timer timer = registry.find("onec.log.delivery.lag").timer();
        Assertions.assertNotNull(timer);
        Assertions.assertEquals(2, timer.count());
        Assertions.assertEquals(8000, timer.totalTime(TimeUnit.MILLISECONDS));
        Assertions.assertEquals("clickhouse", timer.getId().getTag("destination"));
    }

    @Test
    void testIngestLagRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordIngestLag("opensearch", Duration.ofMillis(250));

        Timer timer = registry.find("onec.log.ingest.lag").timer();
        Assertions.assertNotNull(timer);
        Assertions.assertEquals(1, timer.count());
        Assertions.assertEquals("opensearch", timer.getId().getTag("destination"));
    }

    @Test
    void testLagIgnoresNullAndNegative() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordDeliveryLag("loki", null);
        metrics.recordDeliveryLag("loki", Duration.ofSeconds(-5));

        // Nothing recorded for null/negative lag (clock skew / future timestamps), so no meter is created.
        Assertions.assertNull(registry.find("onec.log.delivery.lag").timer());
    }

    @Test
    void testMetricsRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordExport("test-destination", 100, 500);

        Counter counter = registry.find("onec.log.events.exported").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(100.0, counter.count());
        Assertions.assertEquals("test-destination", counter.getId().getTag("destination"));

        Timer timer = registry.find("onec.log.export.duration").timer();
        Assertions.assertNotNull(timer);
        Assertions.assertEquals(1, timer.count());
        Assertions.assertEquals(500, timer.totalTime(TimeUnit.MILLISECONDS));
        Assertions.assertEquals("test-destination", timer.getId().getTag("destination"));
    }

    @Test
    void testReadMetricsRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordRead("test-source.lgp", 1, 10);
        metrics.recordRead("test-source.lgp", 1, 15);

        Counter counter = registry.find("onec.log.events.read").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(2.0, counter.count());
        Assertions.assertEquals("test-source.lgp", counter.getId().getTag("source"));

        Timer timer = registry.find("onec.log.read.duration").timer();
        Assertions.assertNotNull(timer);
        Assertions.assertEquals(2, timer.count());
        Assertions.assertEquals(25, timer.totalTime(TimeUnit.MILLISECONDS));
        Assertions.assertEquals("test-source.lgp", timer.getId().getTag("source"));
    }

    @Test
    void testLostItemsRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordLostItems("clickhouse", 50);

        Counter counter = registry.find("onec.log.events.lost").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(50.0, counter.count());
        Assertions.assertEquals("clickhouse", counter.getId().getTag("destination"));
    }

    @Test
    void testQueryMetricsRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordQuery("opensearch", 150);

        Counter counter = registry.find("onec.log.query.executed").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(1.0, counter.count());
        Assertions.assertEquals("opensearch", counter.getId().getTag("destination"));

        Timer timer = registry.find("onec.log.query.duration").timer();
        Assertions.assertNotNull(timer);
        Assertions.assertEquals(1, timer.count());
        Assertions.assertEquals(150, timer.totalTime(TimeUnit.MILLISECONDS));
        Assertions.assertEquals("opensearch", timer.getId().getTag("destination"));
    }

    @Test
    void testQueryMetricsMultipleInvocations() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordQuery("clickhouse", 100);
        metrics.recordQuery("clickhouse", 200);
        metrics.recordQuery("clickhouse", 300);

        Counter counter = registry.find("onec.log.query.executed").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(3.0, counter.count());

        Timer timer = registry.find("onec.log.query.duration").timer();
        Assertions.assertNotNull(timer);
        Assertions.assertEquals(3, timer.count());
        Assertions.assertEquals(600, timer.totalTime(TimeUnit.MILLISECONDS));
    }

    @Test
    void testQueryErrorMetricsRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordQueryError("elasticsearch");

        Counter counter = registry.find("onec.log.query.errors").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(1.0, counter.count());
        Assertions.assertEquals("elasticsearch", counter.getId().getTag("destination"));
    }

    @Test
    void testQueryErrorMetricsMultipleInvocations() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordQueryError("opensearch");
        metrics.recordQueryError("opensearch");

        Counter counter = registry.find("onec.log.query.errors").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(2.0, counter.count());
    }

    @Test
    void testQueryMetricsPerDestination() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordQuery("clickhouse", 100);
        metrics.recordQuery("opensearch", 200);
        metrics.recordQueryError("clickhouse");
        metrics.recordQueryError("opensearch");

        Counter chQueryCounter = registry.find("onec.log.query.executed")
                .tag("destination", "clickhouse").counter();
        Counter osQueryCounter = registry.find("onec.log.query.executed")
                .tag("destination", "opensearch").counter();
        Assertions.assertNotNull(chQueryCounter);
        Assertions.assertNotNull(osQueryCounter);
        Assertions.assertEquals(1.0, chQueryCounter.count());
        Assertions.assertEquals(1.0, osQueryCounter.count());

        Counter chErrorCounter = registry.find("onec.log.query.errors")
                .tag("destination", "clickhouse").counter();
        Counter osErrorCounter = registry.find("onec.log.query.errors")
                .tag("destination", "opensearch").counter();
        Assertions.assertNotNull(chErrorCounter);
        Assertions.assertNotNull(osErrorCounter);
        Assertions.assertEquals(1.0, chErrorCounter.count());
        Assertions.assertEquals(1.0, osErrorCounter.count());
    }

    @Test
    void testExportWithExporterTag() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordExport("clickhouse", "db1", 100, 500);
        metrics.recordExport("clickhouse", "db2", 200, 300);

        Counter db1Counter = registry.find("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .tag("exporter", "db1").counter();
        Assertions.assertNotNull(db1Counter);
        Assertions.assertEquals(100.0, db1Counter.count());

        Counter db2Counter = registry.find("onec.log.events.exported")
                .tag("destination", "clickhouse")
                .tag("exporter", "db2").counter();
        Assertions.assertNotNull(db2Counter);
        Assertions.assertEquals(200.0, db2Counter.count());
    }

    @Test
    void testInitializeForExporter_registersCountersEagerly() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.initializeForExporter("loki", "mydb");

        Counter exportedCounter = registry.find("onec.log.events.exported")
                .tag("destination", "loki")
                .tag("exporter", "mydb").counter();
        Assertions.assertNotNull(exportedCounter, "exported counter should be eagerly registered");
        Assertions.assertEquals(0.0, exportedCounter.count());

        Timer exportTimer = registry.find("onec.log.export.duration")
                .tag("destination", "loki")
                .tag("exporter", "mydb").timer();
        Assertions.assertNotNull(exportTimer, "export timer should be eagerly registered");

        Counter lostCounter = registry.find("onec.log.events.lost")
                .tag("destination", "loki")
                .tag("exporter", "mydb").counter();
        Assertions.assertNotNull(lostCounter, "lost counter should be eagerly registered");
    }

    @Test
    void testLostItemsWithExporterTag() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordLostItems("clickhouse", "db1", 10);
        metrics.recordLostItems("clickhouse", "db2", 20);

        Counter db1Counter = registry.find("onec.log.events.lost")
                .tag("destination", "clickhouse")
                .tag("exporter", "db1").counter();
        Assertions.assertNotNull(db1Counter);
        Assertions.assertEquals(10.0, db1Counter.count());

        Counter db2Counter = registry.find("onec.log.events.lost")
                .tag("destination", "clickhouse")
                .tag("exporter", "db2").counter();
        Assertions.assertNotNull(db2Counter);
        Assertions.assertEquals(20.0, db2Counter.count());
    }

    /**
     * The 2.8 signatures stay as they were: code compiled against 2.8 links against these exact
     * descriptors. A source-level call cannot tell — an {@code int} argument widens to a {@code long}
     * parameter, so such a change compiles everywhere and fails only at run time, with
     * {@code NoSuchMethodError}.
     */
    @Test
    void testKeepsThe28SignaturesForBinaryCompatibility() {
        Assertions.assertDoesNotThrow(() -> ExportMetrics.class.getMethod("recordLostItems",
                String.class, int.class));
        Assertions.assertDoesNotThrow(() -> ExportMetrics.class.getMethod("recordLostItems",
                String.class, String.class, int.class));
        Assertions.assertDoesNotThrow(() -> ExportMetrics.class.getMethod("recordDiscarded",
                String.class, String.class, String.class, int.class));
    }

    @Test
    void testNullRegistryThrowsNPE() {
        Assertions.assertThrows(NullPointerException.class, () -> new ExportMetrics(null));
    }

    @Test
    void testInitializeForDestination_registersCountersEagerly() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.initializeForDestination("clickhouse");

        Counter exportedCounter = registry.find("onec.log.events.exported")
                .tag("destination", "clickhouse").counter();
        Assertions.assertNotNull(exportedCounter, "exported counter should be eagerly registered");
        Assertions.assertEquals(0.0, exportedCounter.count());

        Timer exportTimer = registry.find("onec.log.export.duration")
                .tag("destination", "clickhouse").timer();
        Assertions.assertNotNull(exportTimer, "export timer should be eagerly registered");
        Assertions.assertEquals(0, exportTimer.count());

        Counter lostCounter = registry.find("onec.log.events.lost")
                .tag("destination", "clickhouse").counter();
        Assertions.assertNotNull(lostCounter, "lost counter should be eagerly registered");
        Assertions.assertEquals(0.0, lostCounter.count());
    }

    @Test
    void testInitializeForDestination_isIdempotent() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.initializeForDestination("loki");
        metrics.initializeForDestination("loki");

        metrics.recordExport("loki", 10, 100);

        Counter counter = registry.find("onec.log.events.exported")
                .tag("destination", "loki").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(10.0, counter.count());
    }

    @Test
    void testInitializeForDestination_nullThrowsNPE() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        Assertions.assertThrows(NullPointerException.class,
                () -> metrics.initializeForDestination(null));
    }

    @Test
    void testRegisterQueueGauge() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        AtomicInteger size = new AtomicInteger(50);
        AtomicInteger capacity = new AtomicInteger(100);

        metrics.registerQueueGauge("testdb", size::get, capacity::get);

        Gauge sizeGauge = registry.find("onec.log.queue.size")
                .tag("exporter", "testdb").gauge();
        Assertions.assertNotNull(sizeGauge, "queue size gauge should be registered");
        Assertions.assertEquals(50.0, sizeGauge.value());

        Gauge capacityGauge = registry.find("onec.log.queue.capacity")
                .tag("exporter", "testdb").gauge();
        Assertions.assertNotNull(capacityGauge, "queue capacity gauge should be registered");
        Assertions.assertEquals(100.0, capacityGauge.value());

        size.set(75);
        Assertions.assertEquals(75.0, sizeGauge.value());
    }

    @Test
    void testQueueBlockedRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordQueueBlocked("testdb");
        metrics.recordQueueBlocked("testdb");

        Counter counter = registry.find("onec.log.queue.blocked")
                .tag("exporter", "testdb").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(2.0, counter.count());
    }

    @Test
    void testBatchSizeRecording() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordBatchSize("testdb", 500);
        metrics.recordBatchSize("testdb", 200);

        DistributionSummary summary = registry.find("onec.log.export.batch.size")
                .tag("exporter", "testdb").summary();
        Assertions.assertNotNull(summary);
        Assertions.assertEquals(2, summary.count());
        Assertions.assertEquals(700.0, summary.totalAmount());
    }

    @Test
    void testBatchSizePerExporter() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordBatchSize("db1", 100);
        metrics.recordBatchSize("db2", 300);

        DistributionSummary db1Summary = registry.find("onec.log.export.batch.size")
                .tag("exporter", "db1").summary();
        DistributionSummary db2Summary = registry.find("onec.log.export.batch.size")
                .tag("exporter", "db2").summary();
        Assertions.assertNotNull(db1Summary);
        Assertions.assertNotNull(db2Summary);
        Assertions.assertEquals(100.0, db1Summary.totalAmount());
        Assertions.assertEquals(300.0, db2Summary.totalAmount());
    }

    @Test
    void testQueueBlockedPerExporter() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordQueueBlocked("db1");
        metrics.recordQueueBlocked("db2");
        metrics.recordQueueBlocked("db2");

        Counter db1Counter = registry.find("onec.log.queue.blocked")
                .tag("exporter", "db1").counter();
        Counter db2Counter = registry.find("onec.log.queue.blocked")
                .tag("exporter", "db2").counter();
        Assertions.assertNotNull(db1Counter);
        Assertions.assertNotNull(db2Counter);
        Assertions.assertEquals(1.0, db1Counter.count());
        Assertions.assertEquals(2.0, db2Counter.count());
    }

    /**
     * The discard series must separate by destination, exporter <em>and</em> reason.
     *
     * <p>Asserted on the tag set rather than on a total, because the older meter families key their
     * maps on the exporter name alone: one exporter writing to two destinations collapses into the
     * first destination's series. A test that sums across tags would happily pass on that bug, so it
     * would not notice the new series inheriting it.
     */
    @Test
    void testDiscardedSeparatesDestinationExporterAndReason() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordDiscarded("clickhouse", "db1", ExportMetrics.DISCARD_REASON_SHUTDOWN, 3);
        metrics.recordDiscarded("loki", "db1", ExportMetrics.DISCARD_REASON_SHUTDOWN, 5);
        metrics.recordDiscarded("clickhouse", "db1",
                ExportMetrics.DISCARD_REASON_QUEUE_FULL_ON_CANCEL, 7);
        metrics.recordDiscarded("clickhouse", "db2", ExportMetrics.DISCARD_REASON_SHUTDOWN, 11);

        Assertions.assertEquals(3.0, discarded(registry, "clickhouse", "db1", "shutdown"),
                "same exporter, different destination must not share a counter");
        Assertions.assertEquals(5.0, discarded(registry, "loki", "db1", "shutdown"));
        Assertions.assertEquals(7.0, discarded(registry, "clickhouse", "db1", "queue_full_on_cancel"),
                "the reason must separate series");
        Assertions.assertEquals(11.0, discarded(registry, "clickhouse", "db2", "shutdown"));
    }

    /** Both discard reasons must exist from startup, so a dashboard never shows a gap. */
    @Test
    void testDiscardedSeriesArePreRegistered() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.initializeForExporter("clickhouse", "db1");

        Assertions.assertEquals(0.0, discarded(registry, "clickhouse", "db1", "shutdown"));
        Assertions.assertEquals(0.0, discarded(registry, "clickhouse", "db1", "queue_full_on_cancel"));
    }

    // --- #51: cursor.failures is pre-seeded so "0" and "no series" are distinguishable.

    /**
     * The key one: {@code EventLogExporter} calls only {@code initializeForExporter} whenever it
     * knows the exporter name — always, in the server — so seeding in the destination path alone
     * would never run there and the runbook's post-upgrade grep would stay empty.
     */
    @Test
    void cursorFailureSeriesIsPreSeededOnTheExporterPath() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.initializeForExporter("clickhouse", "db1");

        Counter counter = registry.find("onec.log.cursor.failures").tag("destination", "clickhouse").counter();
        Assertions.assertNotNull(counter, "cursor.failures must exist before the first failure");
        Assertions.assertEquals(0.0, counter.count());
    }

    @Test
    void cursorFailureSeriesIsPreSeededForDestination() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.initializeForDestination("loki");

        Counter counter = registry.find("onec.log.cursor.failures").tag("destination", "loki").counter();
        Assertions.assertNotNull(counter);
        Assertions.assertEquals(0.0, counter.count());
    }

    /**
     * Guards against the tempting "simplification" of calling {@code initializeForDestination}
     * from {@code initializeForExporter}: that would register {@code events.exported{destination}}
     * next to {@code {destination,exporter}}. The Prometheus registry exposes both tag sets (see
     * {@code ExportMetricsPrometheusContractTest}), so the seed would show up as a phantom zero series
     * with an empty {@code exporter} beside the real ones.
     */
    @Test
    void preSeedDoesNotCreateDestinationOnlyExportedCounterOnExporterPath() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.initializeForExporter("clickhouse", "db1");

        var exported = registry.find("onec.log.events.exported").counters();
        Assertions.assertEquals(1, exported.size(), "exactly one events.exported series");
        Assertions.assertEquals("db1", exported.iterator().next().getId().getTag("exporter"));
    }

    /**
     * Exporter names come from user configuration, so the discard key must not be a string built
     * from a separator a name could contain: with a concatenated key, {@code unregisterExporter}
     * matching on {@code "|" + name + "|"} would also strip series belonging to other exporters.
     */
    @Test
    void testDiscardedKeySurvivesSeparatorInExporterName() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordDiscarded("clickhouse", "db|shutdown", ExportMetrics.DISCARD_REASON_SHUTDOWN, 4);
        metrics.recordDiscarded("clickhouse", "db", ExportMetrics.DISCARD_REASON_SHUTDOWN, 6);

        Assertions.assertEquals(4.0, discarded(registry, "clickhouse", "db|shutdown", "shutdown"));
        Assertions.assertEquals(6.0, discarded(registry, "clickhouse", "db", "shutdown"),
                "a separator inside an exporter name must not collide two keys");

        metrics.unregisterExporter("db");

        Assertions.assertEquals(4.0, discarded(registry, "clickhouse", "db|shutdown", "shutdown"),
                "decommissioning one exporter must not remove another exporter's series");
    }

    private static double discarded(MeterRegistry registry, String destination,
                                    String exporter, String reason) {
        Counter counter = registry.find("onec.log.events.discarded")
                .tag("destination", destination)
                .tag("exporter", exporter)
                .tag("reason", reason)
                .counter();
        Assertions.assertNotNull(counter,
                "missing series destination=" + destination + " exporter=" + exporter
                        + " reason=" + reason);
        return counter.count();
    }

    // --- 2.9 (#53): спилловые gauge тегируются по экспортёру, а не только по бэкенду.

    @Test
    void spillGaugesForTwoExportersOnOneDestinationAreDistinct() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.registerSpillGauges("clickhouse", "db", "a1b2c3d4e5f60718", () -> 1, () -> 10);
        metrics.registerSpillGauges("clickhouse", "db", "f0e9d8c7b6a51423", () -> 3, () -> 30);

        Assertions.assertEquals(2, registry.find("onec.log.spill.pending.files").gauges().size(),
                "одинаковый id заставил бы Micrometer молча оставить первую регистрацию");
        Assertions.assertEquals(1.0, registry.get("onec.log.spill.pending.files")
                .tags("destination", "clickhouse", "exporter", "db", "qualifier", "a1b2c3d4e5f60718")
                .gauge().value());
        Assertions.assertEquals(3.0, registry.get("onec.log.spill.pending.files")
                .tags("destination", "clickhouse", "exporter", "db", "qualifier", "f0e9d8c7b6a51423")
                .gauge().value());
    }

    /**
     * Временные .tmp живут отдельной серией, а не слагаемым в pending.bytes: одно число — это
     * восстановимые данные под потолком max-size-mb, другое — занятое ничем место. Вместе они
     * сводят буфер с {@code du} (ADR-0005, #56).
     */
    @Test
    void spillTempBytesIsItsOwnSeriesAlongsidePendingBytes() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.registerSpillGauges("clickhouse", "db", "a1b2c3d4e5f60718",
                () -> 1, () -> 10, () -> 4096);

        Assertions.assertEquals(10.0, registry.get("onec.log.spill.pending.bytes")
                .tags("destination", "clickhouse", "exporter", "db", "qualifier", "a1b2c3d4e5f60718")
                .gauge().value(), "сироты не должны попадать в бюджетную серию");
        Assertions.assertEquals(4096.0, registry.get("onec.log.spill.temp.bytes")
                .tags("destination", "clickhouse", "exporter", "db", "qualifier", "a1b2c3d4e5f60718")
                .gauge().value());
    }

    /**
     * Хранилище создаётся на каждую сессию экспортёра, а {@code Gauge.Builder.register} — first-wins:
     * без снятия прошлой пары метров серия навсегда осталась бы привязана к закрытому writer'у первой
     * сессии и замерла бы на устаревшем значении.
     */
    @Test
    void reRegisteringSpillGaugesReplacesTheStaleSupplier() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.registerSpillGauges("clickhouse", "db", "a1b2c3d4e5f60718", () -> 1, () -> 10);
        metrics.registerSpillGauges("clickhouse", "db", "a1b2c3d4e5f60718", () -> 5, () -> 50);

        Assertions.assertEquals(1, registry.find("onec.log.spill.pending.bytes").gauges().size());
        Assertions.assertEquals(50.0, registry.get("onec.log.spill.pending.bytes")
                .tags("destination", "clickhouse", "exporter", "db", "qualifier", "a1b2c3d4e5f60718")
                .gauge().value());
    }

    // --- #57: unregisterExporter снимает спилловые gauge ровно своего буфера.

    private static final String QA = "a1b2c3d4e5f60718";
    private static final String QB = "f0e9d8c7b6a51423";

    private static long spillGaugeCount(MeterRegistry registry, String qualifier) {
        return registry.find("onec.log.spill.pending.files").tag("qualifier", qualifier).gauges().size()
                + registry.find("onec.log.spill.pending.bytes").tag("qualifier", qualifier).gauges().size();
    }

    /**
     * Красный на текущем коде (не снимается ни один) и красный на наивном фиксе «только по
     * exporter» (снялись бы оба): одна ИБ, два квалификатора, снимается ровно один.
     */
    @Test
    void unregisterExporterRemovesOnlyTheSpillGaugesOfThatQualifier() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        metrics.registerSpillGauges("clickhouse", "db", QA, () -> 1, () -> 10);
        metrics.registerSpillGauges("loki", "db", QB, () -> 3, () -> 30);

        metrics.unregisterExporter("db", QA);

        Assertions.assertEquals(0, spillGaugeCount(registry, QA), "own buffer's gauges must be gone");
        Assertions.assertEquals(2, spillGaugeCount(registry, QB), "sibling's buffer must be untouched");
    }

    /**
     * Beyond the buffer's gauges, the replay and quarantine counters and the cursor gauge are keyed by
     * {@code {destination, exporter, qualifier}} too: they go with their exporter, and a namesake
     * exporter's stay.
     */
    @Test
    void unregisterExporterRemovesItsReplayQuarantineAndCursorMeters() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        for (String qualifier : new String[] {QA, QB}) {
            metrics.registerSpillGauges("clickhouse", "db", qualifier, new ExportMetrics.SpillGaugeSources(
                    () -> 0, () -> 0, () -> 0, () -> 0, () -> 0, () -> 0));
            metrics.registerCursorPendingGauge("clickhouse", "db", qualifier, () -> 0);
        }

        metrics.unregisterExporter("db", QA);

        for (String name : new String[] {"onec.log.spill.replay.failures", "onec.log.events.spill.quarantined",
                "onec.log.cursor.pending.batches"}) {
            Assertions.assertTrue(registry.find(name).tag("qualifier", QA).meters().isEmpty(),
                    name + ": the stopped exporter's meter must be gone");
            Assertions.assertEquals(1, registry.find(name).tag("qualifier", QB).meters().size(),
                    name + ": the namesake's meter must stay");
        }
    }

    @Test
    void unregisterExporterRemovesSpillGaugesRegardlessOfDestination() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        metrics.registerSpillGauges("victorialogs", "db", QA, () -> 1, () -> 10);

        // The manager does not know the destination; (exporter, qualifier) must be enough.
        metrics.unregisterExporter("db", QA);

        Assertions.assertEquals(0, spillGaugeCount(registry, QA));
    }

    /**
     * Квалифицированный вызов не трогает {@code _none}: серия без квалификатора может принадлежать
     * другому экспортёру той же ИБ (ключ включает destination, поэтому {@code (clickhouse, db,
     * _none)} и {@code (loki, db, _none)} сосуществуют). Снятие «заодно» было бы ровно порчей
     * соседа — тем, от чего этот метод и защищает.
     */
    @Test
    void unregisterExporterWithQualifierKeepsTheUnqualifiedSentinelGauges() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        metrics.registerSpillGauges("clickhouse", "db", null, () -> 1, () -> 10);
        metrics.registerSpillGauges("loki", "db", null, () -> 2, () -> 20);
        metrics.registerSpillGauges("clickhouse", "db", QA, () -> 3, () -> 30);

        metrics.unregisterExporter("db", QA);

        Assertions.assertEquals(0, spillGaugeCount(registry, QA), "own buffer's gauges must be gone");
        Assertions.assertEquals(2, registry.find("onec.log.spill.pending.files")
                .tags("exporter", "db", "qualifier", "_none").gauges().size(),
                "unqualified series belong to somebody else's buffer — leave them alone");
    }

    /** Обратная сторона: вызов без квалификатора снимает именно {@code _none} своего имени. */
    @Test
    void unregisterExporterWithoutQualifierRemovesOnlyItsOwnSentinelGauges() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        metrics.registerSpillGauges("clickhouse", "db", null, () -> 1, () -> 10);
        metrics.registerSpillGauges("clickhouse", "other", null, () -> 2, () -> 20);
        metrics.registerSpillGauges("clickhouse", "db", QA, () -> 3, () -> 30);

        metrics.unregisterExporter("db");

        Assertions.assertEquals(0, registry.find("onec.log.spill.pending.files")
                .tags("exporter", "db", "qualifier", "_none").gauges().size());
        Assertions.assertEquals(1, registry.find("onec.log.spill.pending.files")
                .tags("exporter", "other", "qualifier", "_none").gauges().size(),
                "the sentinel of another exporter is not ours");
        Assertions.assertEquals(2, spillGaugeCount(registry, QA),
                "a qualified buffer needs the two-argument overload");
    }

    /** Карта не течёт: вместе с метрами уходит и запись с сильной ссылкой на supplier writer'а. */
    @Test
    void unregisterExporterDropsSpillGaugeCacheEntries() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        metrics.registerSpillGauges("clickhouse", "db", QA, () -> 1, () -> 10);
        metrics.unregisterExporter("db", QA);

        // A re-registration after removal must not find a stale entry to "replace": if the map
        // still held the old pair, compute() would try to remove already-removed meters and the
        // fresh registration would be the only one — indistinguishable here. So check the meter
        // count both after removal and after re-registration.
        Assertions.assertEquals(0, spillGaugeCount(registry, QA));
        metrics.registerSpillGauges("clickhouse", "db", QA, () -> 5, () -> 50);
        Assertions.assertEquals(2, spillGaugeCount(registry, QA));
        Assertions.assertEquals(50.0, registry.get("onec.log.spill.pending.bytes")
                .tags("destination", "clickhouse", "exporter", "db", "qualifier", QA).gauge().value());
    }

    /**
     * Снятие не зависит от того, числится ли имя в {@code trackedExporters}: пока снятие
     * охранялось этим именем, второй вызов уходил ранним выходом и оставлял спилловые gauge
     * зарегистрированными на весь процесс.
     */
    @Test
    void unregisterExporterIsIdempotentForSpillGauges() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        metrics.initializeForExporter("clickhouse", "db");
        metrics.unregisterExporter("db"); // имя больше не отслеживается
        metrics.registerSpillGauges("clickhouse", "db", QA, () -> 1, () -> 10);

        metrics.unregisterExporter("db", QA);

        Assertions.assertEquals(0, spillGaugeCount(registry, QA),
                "spill gauges must be removed even when the exporter is no longer tracked");
        Assertions.assertDoesNotThrow(() -> metrics.unregisterExporter("db", QA));
    }

    /**
     * Совместимая перегрузка обязана давать ТОТ ЖЕ набор меток: Prometheus не принимает одно имя
     * метрики с разными наборами меток.
     */
    @Test
    @SuppressWarnings("removal")
    void deprecatedOverloadRegistersWithSentinelTagsAndKeepsTheTagSetUniform() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.registerSpillGauges("clickhouse", () -> 7, () -> 70);

        Gauge gauge = registry.get("onec.log.spill.pending.files")
                .tags("destination", "clickhouse", "exporter", "_unknown", "qualifier", "_none")
                .gauge();
        Assertions.assertEquals(7.0, gauge.value());
        Assertions.assertEquals(3, gauge.getId().getTags().size());
    }

    /**
     * GitLab #115: метры circuit breaker хранилища ключуются экспортёром, а их метка {@code name} — имя
     * circuit breaker. Если у новой сессии circuit breaker назван иначе, чем у прежней (своё хранилище с
     * именем из конфигурации), метры регистрируются под новым именем, а прежние снимаются: иначе серии
     * экспортёра остались бы под чужим именем.
     */
    @Test
    void bindingABreakerOfAnotherNameReplacesTheBreakerMeters() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.bindCircuitBreaker("custom", "db", QA, CircuitBreaker.builder("a-storage").build());
        metrics.bindCircuitBreaker("custom", "db", QA, CircuitBreaker.builder("b-storage").build());

        Assertions.assertEquals(List.of(), breakerMetersNamed(registry, "a-storage"),
                "the meters of the previous name are removed");
        Assertions.assertEquals(9, breakerMetersNamed(registry, "b-storage").size(),
                "state, failures, three call outcomes and four transitions under the new name");
        Assertions.assertEquals(0.0, registry.get("onec.log.circuit.breaker.state")
                .tags("name", "b-storage", "exporter", "db", "qualifier", QA).gauge().value(),
                "the gauge reads the new session's breaker, CLOSED");
    }

    @Test
    void negativeDurationsAreClampedToZero() {
        MeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordRead("20250714000000.lgp", 1, -4L);
        metrics.recordExport("loki", "db", QA, 10, -2L);
        metrics.recordExport("loki", 5, -1L);
        metrics.recordQuery("clickhouse", -5L);
        metrics.recordSpillReplayDuration("loki", -3L);

        Assertions.assertEquals(1L, registry.get("onec.log.read.duration")
                .tag("source", "20250714000000.lgp").timer().count());
        Assertions.assertEquals(1L, registry.get("onec.log.export.duration")
                .tags("destination", "loki", "exporter", "db").timer().count());
        Assertions.assertEquals(1L, registry.get("onec.log.query.duration")
                .tag("destination", "clickhouse").timer().count());
        Assertions.assertEquals(1L, registry.get("onec.log.spill.replay.duration")
                .tag("destination", "loki").timer().count());
    }

    private static List<Meter.Id> breakerMetersNamed(MeterRegistry registry, String name) {
        return registry.getMeters().stream()
                .map(Meter::getId)
                .filter(id -> id.getName().startsWith("onec.log.circuit.breaker."))
                .filter(id -> name.equals(id.getTag("name")))
                .toList();
    }
}
