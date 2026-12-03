package com.onec.log.starter;

import com.onec.log.model.ObjectType;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract between {@link MicrometerParserMetrics} and the Prometheus rule that reads it.
 *
 * <p><b>Consumers of this contract:</b> {@code OnecLogParserDataDropped},
 * {@code OnecLogReaderRotationForced} (#145), and {@code OnecLogParserReferencesMissing} (#154) in
 * {@code dev/prometheus/rules-onec-log.yml}; that file carries a pointer back here. The promtool
 * test next to the rule pins it against <em>hand-written</em> series, so it stays green when the
 * Java side renames the counter or tags it — the rule would then match nothing and the alert would
 * never fire. Same reasoning as {@code ExportMetricsPrometheusContractTest} in
 * {@code onec-log-exporter}, asserted on the exposition text for the same reason: the naming
 * translation, {@code baseUnit} included, happens on the way out.
 *
 * <p>Besides the name and the label set, the rule's comment relies on <em>when</em> the series
 * appears. The counter is registered on the first drop and is already non-zero on its first
 * scrape, which {@code increase()} cannot see; the rule's second branch, "a non-zero series younger
 * than an hour", exists for exactly that. So the lazy registration is pinned too, and on the path
 * where it would realistically break: the other per-file meters are registered on the first parsed
 * event, and a dropped counter joining them at zero would be the natural refactoring. Every other
 * call for the same file therefore runs before the "no series yet" snapshot.
 *
 * <p>The missing-reference counter is read by {@code OnecLogParserReferencesMissing} (#154) and
 * needs the same lazy start, so its name, labels, and lazy registration are pinned here too.
 *
 * @see <a href="file:../../../../../../../../dev/prometheus/rules-onec-log.yml">rules-onec-log.yml</a>
 */
@DisplayName("MicrometerParserMetrics — контракт счётчиков сброшенных символов и недостающих ссылок")
class MicrometerParserMetricsPrometheusContractTest {

    private static final String DROPPED = "onec_log_parser_data_dropped_characters_total";
    private static final String ROTATION_FORCED = "onec_log_reader_rotation_forced_total";
    private static final String LOCK_WAIT = "onec_log_reader_lock_wait_seconds";
    private static final String FILE = "20260928000000.lgp";
    private static final String MISSING = "onec_log_parser_references_missing_total";
    private static final String LGF = "/var/1c/1Cv8Log/1Cv8.lgf";

    @Test
    @DisplayName("onec_log_parser_data_dropped_characters_total — ряд по {file}, появляется при "
            + "первом сбросе сразу с его числом, а не с другими метрами файла")
    void droppedCounterAppearsOnTheFirstDropWithItsCount() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerParserMetrics metrics = new MicrometerParserMetrics(registry);
        metrics.recordEventParsed(FILE, 3);
        metrics.recordEventSkipped(FILE);
        metrics.recordLockWait(FILE, 1);
        metrics.recordParseError(FILE, "oversized");
        metrics.recordRotationForced(FILE);

        String before = registry.scrape();
        assertEquals(List.of(), samples(before),
                () -> "ряд обязан появляться только при сбросе, а не с другими метрами файла — "
                        + "на это опирается вторая ветка OnecLogParserDataDropped; экспозиция:\n"
                        + before);

        metrics.recordDataDropped(FILE, 5000);

        String after = registry.scrape();
        assertEquals(List.of(DROPPED + "{file=\"20260928000000.lgp\"} 5000.0"), samples(after),
                () -> "счётчик сброшенных символов разошёлся с OnecLogParserDataDropped в "
                        + "dev/prometheus/rules-onec-log.yml; экспозиция:\n" + after);
    }

    @Test
    @DisplayName("onec_log_parser_references_missing_total — ряд по {file, type}, появляется при первом промахе "
            + "сразу с единицей")
    void missingReferenceCounterAppearsOnTheFirstMiss() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerParserMetrics metrics = new MicrometerParserMetrics(registry);
        metrics.registerCacheGauges(LGF, () -> 0.5, () -> 1, () -> 0);
        metrics.recordParseError(LGF, "read");

        String before = registry.scrape();
        assertEquals(List.of(), samples(before, MISSING),
                () -> "ряд обязан появляться только при промахе; экспозиция:\n" + before);

        metrics.recordReferenceMissing(LGF, ObjectType.METADATA);

        String after = registry.scrape();
        assertEquals(List.of(MISSING + "{file=\"" + LGF + "\",type=\"metadata\"} 1.0"), samples(after, MISSING),
                () -> "счётчик недостающих ссылок разошёлся с OnecLogParserReferencesMissing в "
                        + "dev/prometheus/rules-onec-log.yml; экспозиция:\n" + after);
    }

    @Test
    @DisplayName("onec_log_reader_rotation_forced_total — ряд по {file}, появляется при первой "
            + "принудительной ротации сразу с единицей, а не с другими метрами файла (#145)")
    void forcedRotationCounterAppearsOnTheFirstForcedRotation() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerParserMetrics metrics = new MicrometerParserMetrics(registry);
        metrics.recordEventParsed(FILE, 3);
        metrics.recordEventSkipped(FILE);
        metrics.recordLockWait(FILE, 1);
        metrics.recordParseError(FILE, "read");
        metrics.recordDataDropped(FILE, 5000);

        String before = registry.scrape();
        assertEquals(List.of(), samples(before, ROTATION_FORCED),
                () -> "ряд обязан появляться только при принудительной ротации, а не с другими метрами файла — "
                        + "на это опирается вторая ветка OnecLogReaderRotationForced; экспозиция:\n" + before);

        metrics.recordRotationForced(FILE);

        String after = registry.scrape();
        assertEquals(List.of(ROTATION_FORCED + "{file=\"" + FILE + "\"} 1.0"), samples(after, ROTATION_FORCED),
                () -> "счётчик принудительных ротаций разошёлся с OnecLogReaderRotationForced в "
                        + "dev/prometheus/rules-onec-log.yml; экспозиция:\n" + after);
    }

    @Test
    @DisplayName("onec_log_reader_lock_wait_seconds — summary с quantile=0.5/0.95/0.99 без _bucket (#63)")
    void lockWaitPublishesQuantilesWithoutBuckets() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerParserMetrics metrics = new MicrometerParserMetrics(registry);
        metrics.recordLockWait(FILE, 12);

        String scrape = registry.scrape();
        for (String q : Set.of("0.5", "0.95", "0.99")) {
            assertTrue(scrape.lines().anyMatch(line ->
                            line.startsWith(LOCK_WAIT + "{file=\"" + FILE + "\",quantile=\"" + q + "\"} ")),
                    () -> "ожидался quantile=\"" + q + "\" для " + LOCK_WAIT
                            + " (читает exporter-performance.json); экспозиция:\n" + scrape);
        }
        assertFalse(scrape.contains(LOCK_WAIT + "_bucket"),
                () -> "гистограмма _bucket не должна публиковаться (решение #63); экспозиция:\n" + scrape);
    }

    private static List<String> samples(String scrape) {
        return samples(scrape, DROPPED);
    }

    private static List<String> samples(String scrape, String name) {
        return scrape.lines()
                .filter(line -> !line.startsWith("#"))
                .filter(line -> line.startsWith(name + " ") || line.startsWith(name + "{"))
                .toList();
    }
}
