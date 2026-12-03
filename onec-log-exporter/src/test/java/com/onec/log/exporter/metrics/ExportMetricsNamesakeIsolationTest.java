package com.onec.log.exporter.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Two exporters of the <em>same</em> information base writing to different storages — the standard
 * multi-storage configuration since 2.5, where {@code ExporterKey} is {@code path|storageId} and the
 * database name alone no longer identifies an exporter.
 *
 * <p>The per-exporter meter maps used to be keyed by that database name, so the two collapsed onto
 * one meter: the second exporter's events landed on the first one's {@code destination}, and
 * decommissioning either took the meters away from both. See issue #62.
 */
@DisplayName("ExportMetrics — экспортёры-однофамильцы не делят метры")
class ExportMetricsNamesakeIsolationTest {

    private static final String DB = "db";
    private static final String QUALIFIER_A = "aaaaaaaaaaaaaaaa";
    private static final String QUALIFIER_B = "bbbbbbbbbbbbbbbb";

    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
    }

    @Test
    @DisplayName("две ИБ-однофамильца в разные хранилища дают две серии events.exported со своим destination")
    void eventsExportedKeepsEachDestination() {
        metrics.recordExport("clickhouse", DB, 10, 1L);
        metrics.recordExport("loki", DB, 20, 1L);

        Counter clickhouse = exportedCounter("clickhouse");
        Counter loki = exportedCounter("loki");

        assertNotNull(clickhouse, "серия events.exported{destination=clickhouse} отсутствует");
        assertNotNull(loki, "события второго экспортёра ушли в чужой destination — метр общий");
        assertEquals(10.0, clickhouse.count());
        assertEquals(20.0, loki.count());
    }

    @Test
    @DisplayName("остановка одного не снимает счётчики соседа")
    void unregisterKeepsNamesakeCounters() {
        metrics.recordExport("clickhouse", DB, QUALIFIER_A, 10, 1L);
        metrics.recordExport("loki", DB, QUALIFIER_B, 20, 1L);

        metrics.unregisterExporter(DB, QUALIFIER_A);

        assertNull(exportedCounter("clickhouse"), "метры остановленного экспортёра должны быть сняты");
        Counter survivor = exportedCounter("loki");
        assertNotNull(survivor, "снятие однофамильца унесло счётчик соседа");
        assertEquals(20.0, survivor.count(), "счётчик соседа пересоздан и потерял накопленное");
    }

    /**
     * У {@code events.discarded} нет тега qualifier: однофамильцы в одно хранилище делят один счётчик,
     * и снимать его можно, только когда ключа соседа в карте не осталось.
     */
    @Test
    @DisplayName("остановка одного не снимает общий счётчик отброшенных событий")
    void unregisterKeepsNamesakeDiscardCounter() {
        metrics.recordDiscarded("clickhouse", DB, QUALIFIER_A, ExportMetrics.DISCARD_REASON_SHUTDOWN, 3);
        metrics.recordDiscarded("clickhouse", DB, QUALIFIER_B, ExportMetrics.DISCARD_REASON_SHUTDOWN, 5);

        metrics.unregisterExporter(DB, QUALIFIER_A);

        Counter survivor = registry.find("onec.log.events.discarded").tag("exporter", DB).counter();
        assertNotNull(survivor, "снятие однофамильца унесло общий счётчик соседа");
        assertEquals(8.0, survivor.count(), "общий счётчик пересоздан и потерял накопленное");
    }

    @Test
    @DisplayName("остановка одного не снимает queue-gauge соседа")
    void unregisterKeepsNamesakeQueueGauges() {
        metrics.registerQueueGauge(DB, QUALIFIER_A, () -> 1, () -> 100);
        metrics.registerQueueGauge(DB, QUALIFIER_B, () -> 2, () -> 100);

        metrics.unregisterExporter(DB, QUALIFIER_A);

        assertEquals(1, queueGauges().size(),
                "gauge onec.log.queue.size{exporter=db} снят вместе с однофамильцем, "
                        + "хотя второй экспортёр ещё жив");
    }

    @Test
    @DisplayName("снятие последнего однофамильца убирает queue-gauge")
    void unregisterLastNamesakeRemovesQueueGauges() {
        metrics.registerQueueGauge(DB, QUALIFIER_A, () -> 1, () -> 100);
        metrics.registerQueueGauge(DB, QUALIFIER_B, () -> 2, () -> 100);

        metrics.unregisterExporter(DB, QUALIFIER_A);
        metrics.unregisterExporter(DB, QUALIFIER_B);

        assertEquals(0, queueGauges().size(), "после ухода обоих gauge должен исчезнуть");
    }

    @Test
    @DisplayName("остановка одного не снимает queue.blocked и batch.size соседа")
    void unregisterKeepsNamesakeExporterScopedMeters() {
        metrics.recordQueueBlocked(DB, QUALIFIER_A);
        metrics.recordQueueBlocked(DB, QUALIFIER_B);
        metrics.recordBatchSize(DB, QUALIFIER_A, 500);
        metrics.recordBatchSize(DB, QUALIFIER_B, 700);

        metrics.unregisterExporter(DB, QUALIFIER_A);

        assertNotNull(registry.find("onec.log.queue.blocked").tag("exporter", DB).counter(),
                "queue.blocked соседа снят вместе с однофамильцем");
        assertNotNull(registry.find("onec.log.export.batch.size").tag("exporter", DB).summary(),
                "export.batch.size соседа снят вместе с однофамильцем");
    }

    /**
     * Тег-сет {@code {exporter}} общий, поэтому Micrometer отдаёт однофамильцам один и тот же метр,
     * и решение «снимать ли его» принимается по наличию другого живого ключа. Пока
     * queue.blocked/batch.size создавались лениво, у соседа, который ещё ни разу не блокировался,
     * ключа не было — и снятие первого уносило общую серию, хотя владелец жив.
     */
    @Test
    @DisplayName("сосед, который ещё ничего не записал, не теряет общую серию при снятии первого")
    void unregisterKeepsSeriesForNamesakeThatHasNotRecordedYet() {
        metrics.initializeForExporter("clickhouse", DB, QUALIFIER_A);
        metrics.initializeForExporter("loki", DB, QUALIFIER_B);
        metrics.recordQueueBlocked(DB, QUALIFIER_A);
        metrics.recordBatchSize(DB, QUALIFIER_A, 500);

        metrics.unregisterExporter(DB, QUALIFIER_A);

        assertNotNull(registry.find("onec.log.queue.blocked").tag("exporter", DB).counter(),
                "queue.blocked снят, хотя второй экспортёр жив — просто ещё не блокировался");
        assertNotNull(registry.find("onec.log.export.batch.size").tag("exporter", DB).summary(),
                "export.batch.size снят, хотя второй экспортёр жив");
        assertNotNull(registry.find("onec.log.events.spilled.exported")
                        .tag("destination", "loki").tag("exporter", DB).counter(),
                "spilled.exported соседа снят вместе с однофамильцем");
    }

    @Test
    @DisplayName("queue.size суммирует очереди живых однофамильцев и переживает рестарт сессии")
    void queueSizeAggregatesLiveNamesakes() {
        metrics.registerQueueGauge(DB, QUALIFIER_A, () -> 3, () -> 100);
        metrics.registerQueueGauge(DB, QUALIFIER_B, () -> 4, () -> 100);

        assertEquals(7.0, queueSizeValue(), "серия должна складывать очереди обоих владельцев");
        assertEquals(1, queueGauges().size(), "тег-сет {exporter} допускает ровно одну серию");

        // Рестарт сессии второго: та же пара (имя, квалификатор), новая очередь.
        metrics.registerQueueGauge(DB, QUALIFIER_B, () -> 40, () -> 100);
        assertEquals(43.0, queueSizeValue(), "перерегистрация должна вытеснить очередь мёртвой сессии");

        metrics.unregisterExporter(DB, QUALIFIER_A);
        assertEquals(40.0, queueSizeValue(), "после ухода одного остаётся очередь второго");
    }

    private double queueSizeValue() {
        var gauge = registry.find("onec.log.queue.size").tag("exporter", DB).gauge();
        assertNotNull(gauge, "серия onec.log.queue.size отсутствует");
        return gauge.value();
    }

    @Test
    @DisplayName("cardinality-gauge отпускает имя только когда ушёл последний однофамилец")
    void trackedExportersReleasedOnLastNamesake() {
        metrics.recordExport("clickhouse", DB, QUALIFIER_A, 10, 1L);
        metrics.recordExport("loki", DB, QUALIFIER_B, 20, 1L);

        metrics.unregisterExporter(DB, QUALIFIER_A);
        assertEquals(1.0, trackedExporters(), "имя ещё обслуживается вторым экспортёром");

        metrics.unregisterExporter(DB, QUALIFIER_B);
        assertEquals(0.0, trackedExporters(), "после ухода обоих имя должно освободиться");
    }

    @Test
    @DisplayName("переполнившие экспортёры сходятся в один бакет _overflow независимо от квалификатора")
    void overflowBucketCollapsesRegardlessOfQualifier() {
        SimpleMeterRegistry small = new SimpleMeterRegistry();
        ExportMetrics guarded = new ExportMetrics(small, 1);

        guarded.recordExport("clickhouse", "first", "q0", 1, 1L);
        guarded.recordExport("clickhouse", "second", QUALIFIER_A, 10, 1L);
        guarded.recordExport("clickhouse", "third", QUALIFIER_B, 20, 1L);

        Counter overflow = small.find("onec.log.events.exported")
                .tag("destination", "clickhouse").tag("exporter", "_overflow").counter();
        assertNotNull(overflow, "переполнившие экспортёры должны агрегироваться в _overflow");
        assertEquals(30.0, overflow.count(), "оба переполнивших пишут в один бакет");
        assertEquals(2, small.find("onec.log.events.exported").counters().size(),
                "серий должно быть две: своя у first и общая _overflow");
    }

    private Counter exportedCounter(String destination) {
        return registry.find("onec.log.events.exported")
                .tag("destination", destination)
                .tag("exporter", DB)
                .counter();
    }

    private List<Meter> queueGauges() {
        return registry.getMeters().stream()
                .filter(m -> "onec.log.queue.size".equals(m.getId().getName()))
                .toList();
    }

    private double trackedExporters() {
        var gauge = registry.find("onec.log.metrics.tracked.exporters").gauge();
        assertNotNull(gauge);
        return gauge.value();
    }
}
