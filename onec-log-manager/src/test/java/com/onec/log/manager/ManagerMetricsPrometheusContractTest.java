package com.onec.log.manager;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Contract between {@link ManagerMetrics} and the Prometheus rule that reads it.
 *
 * <p><b>Consumer of this contract:</b> {@code OnecLogExportersFailing} in
 * {@code dev/prometheus/rules-onec-log.yml}; that file carries a pointer back here. The promtool
 * test next to the rule pins it against <em>hand-written</em> series, so it stays green when the
 * Java side renames the gauge or tags it — the rule would then match nothing and the alert would
 * never fire. Same reasoning as {@code ExportMetricsPrometheusContractTest} in
 * {@code onec-log-exporter}, asserted on the exposition text for the same reason: the naming
 * translation happens on the way out.
 *
 * @see <a href="file:../../../../../../../../dev/prometheus/rules-onec-log.yml">rules-onec-log.yml</a>
 */
@DisplayName("ManagerMetrics — контракт гейджа отказов с правилом Prometheus")
class ManagerMetricsPrometheusContractTest {

    private static final String FAILING = "onec_log_manager_exporters_failing";
    private static final String WATCHERS_READ_FAILED = "onec_log_manager_watchers_read_failed";

    @Test
    @DisplayName("onec_log_manager_exporters_failing — один ряд без меток, со значением поставщика")
    void failingGaugeIsASingleUnlabelledSeries() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        new ManagerMetrics(registry, gaugeSource(0, 0, 3, 0));

        String scrape = registry.scrape();
        List<String> samples = scrape.lines()
                .filter(line -> !line.startsWith("#"))
                .filter(line -> line.startsWith(FAILING + " ") || line.startsWith(FAILING + "{"))
                .toList();

        assertEquals(List.of(FAILING + " 3.0"), samples,
                () -> "гейдж отказов разошёлся с OnecLogExportersFailing в "
                        + "dev/prometheus/rules-onec-log.yml; экспозиция:\n" + scrape);
    }

    @Test
    @DisplayName("onec_log_manager_watchers_read_failed — один ряд без меток, со значением поставщика (#162)")
    void watchersReadFailedGaugeIsASingleUnlabelledSeries() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        new ManagerMetrics(registry, gaugeSource(0, 0, 0, 2));

        String scrape = registry.scrape();
        List<String> samples = scrape.lines()
                .filter(line -> !line.startsWith("#"))
                .filter(line -> line.startsWith(WATCHERS_READ_FAILED + " ")
                        || line.startsWith(WATCHERS_READ_FAILED + "{"))
                .toList();

        assertEquals(List.of(WATCHERS_READ_FAILED + " 2.0"), samples,
                () -> "гейдж сбоев чтения 1CV8Clst.lst разошёлся с OnecLogClusterReadFailed в "
                        + "dev/prometheus/rules-onec-log.yml; экспозиция:\n" + scrape);
    }

    private static ManagerGaugeSource gaugeSource(int active, int waiting, int failing, int readFailed) {
        return new ManagerGaugeSource() {
            @Override
            public int activeExporters() {
                return active;
            }

            @Override
            public int admissionWaiting() {
                return waiting;
            }

            @Override
            public int failingExporters() {
                return failing;
            }

            @Override
            public int failingReadWatchers() {
                return readFailed;
            }
        };
    }
}
