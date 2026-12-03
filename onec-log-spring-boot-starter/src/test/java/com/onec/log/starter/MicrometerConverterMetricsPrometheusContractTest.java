package com.onec.log.starter;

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
 * Contract between {@link MicrometerConverterMetrics} and the Prometheus rules that read it.
 *
 * <p><b>Consumers of this contract:</b> {@code OnecLogConverterFailures} and
 * {@code OnecLogConverterPoisonSkipped} in {@code dev/prometheus/rules-onec-log.yml}; that file
 * carries a pointer back here. The promtool tests next to the rules pin them against
 * <em>hand-written</em> series, so they stay green when the Java side renames a counter or tags it —
 * the rule would then match nothing and the alert would never fire. Same reasoning as
 * {@code MicrometerParserMetricsPrometheusContractTest}, asserted on the exposition text for the same
 * reason: the naming translation happens on the way out.
 *
 * <p>Besides the name and the label set, the rules rely on <em>when</em> the series appears. They are
 * plain {@code increase()} with no "young series" branch, which sees a loss only on a series that was
 * already scraped at zero. Both counters are registered together with the file's other meters, so
 * they are zero by the time the first loss lands — as long as some other call for that file came
 * first. Each test takes the call that realistically does come first: a converted event for
 * {@code failures}, and the reference timeouts that precede every poison skip (a record is declared
 * poison only after {@code MAX_POISON_RESTARTS} of them) for {@code poison_skipped}. Registering
 * either counter lazily, on its own first increment, turns these red.
 *
 * @see <a href="file:../../../../../../../../dev/prometheus/rules-onec-log.yml">rules-onec-log.yml</a>
 */
@DisplayName("MicrometerConverterMetrics — контракт счётчиков потери с алертами")
class MicrometerConverterMetricsPrometheusContractTest {

    private static final String FAILURES = "onec_log_converter_failures_total";
    private static final String POISON = "onec_log_converter_poison_skipped_total";
    private static final String DURATION = "onec_log_converter_duration_seconds";
    private static final String FILE = "20261009000000.lgp";

    @Test
    @DisplayName("onec_log_converter_failures_total — ряд по {file}, нулём уже после первого "
            + "сконвертированного события файла")
    void failuresIsScrapedAtZeroBeforeTheFirstFailure() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerConverterMetrics metrics = new MicrometerConverterMetrics(registry);
        metrics.recordConversionDuration(FILE, 1);

        String before = registry.scrape();
        assertEquals(List.of(FAILURES + "{file=\"" + FILE + "\"} 0.0"), samples(before, FAILURES),
                () -> "ряд обязан появляться нулём вместе с прочими метрами файла — без этого "
                        + "OnecLogConverterFailures не видит первую ошибку; экспозиция:\n" + before);

        metrics.recordConversionFailure(FILE);

        String after = registry.scrape();
        assertEquals(List.of(FAILURES + "{file=\"" + FILE + "\"} 1.0"), samples(after, FAILURES),
                () -> "счётчик ошибок конвертации разошёлся с OnecLogConverterFailures в "
                        + "dev/prometheus/rules-onec-log.yml; экспозиция:\n" + after);
    }

    @Test
    @DisplayName("onec_log_converter_poison_skipped_total — ряд по {file}, нулём уже после таймаута "
            + "разрешения ссылок")
    void poisonSkippedIsScrapedAtZeroBeforeTheFirstSkip() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerConverterMetrics metrics = new MicrometerConverterMetrics(registry);
        metrics.recordReferenceTimeout(FILE);

        String before = registry.scrape();
        assertEquals(List.of(POISON + "{file=\"" + FILE + "\"} 0.0"), samples(before, POISON),
                () -> "ряд обязан появляться нулём уже на таймауте, который предшествует пропуску — "
                        + "без этого OnecLogConverterPoisonSkipped не видит пропуск; экспозиция:\n" + before);

        metrics.recordPoisonSkipped(FILE);

        String after = registry.scrape();
        assertEquals(List.of(POISON + "{file=\"" + FILE + "\"} 1.0"), samples(after, POISON),
                () -> "счётчик пропущенных ядовитых записей разошёлся с OnecLogConverterPoisonSkipped в "
                        + "dev/prometheus/rules-onec-log.yml; экспозиция:\n" + after);
    }

    @Test
    @DisplayName("onec_log_converter_duration_seconds — summary с quantile=0.5/0.95/0.99 без _bucket (#63)")
    void conversionDurationPublishesQuantilesWithoutBuckets() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerConverterMetrics metrics = new MicrometerConverterMetrics(registry);
        metrics.recordConversionDuration(FILE, 5);

        String scrape = registry.scrape();
        Set<String> quantiles = Set.of("0.5", "0.95", "0.99");
        for (String q : quantiles) {
            assertTrue(scrape.lines().anyMatch(line ->
                            line.startsWith(DURATION + "{file=\"" + FILE + "\",quantile=\"" + q + "\"} ")),
                    () -> "ожидался quantile=\"" + q + "\" для " + DURATION
                            + " (читает exporter-performance.json); экспозиция:\n" + scrape);
        }
        assertFalse(scrape.contains(DURATION + "_bucket"),
                () -> "гистограмма _bucket не должна публиковаться (решение #63); экспозиция:\n" + scrape);
    }

    private static List<String> samples(String scrape, String name) {
        return scrape.lines()
                .filter(line -> !line.startsWith("#"))
                .filter(line -> line.startsWith(name + " ") || line.startsWith(name + "{"))
                .toList();
    }
}
