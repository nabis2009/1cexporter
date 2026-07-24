package com.onec.log.manager;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.Objects;
import java.util.function.Supplier;

public class ManagerMetrics {

    private final Counter startedCounter;
    private final Counter stoppedCounter;
    private final Counter errorCounter;
    private final Counter configReloadCounter;

    public ManagerMetrics(MeterRegistry registry, Supplier<Number> activeExportersGauge) {
        this(registry, activeExportersGauge, () -> 0);
    }

    public ManagerMetrics(MeterRegistry registry, Supplier<Number> activeExportersGauge,
                          Supplier<Number> admissionWaitingGauge) {
        Objects.requireNonNull(registry);
        Objects.requireNonNull(activeExportersGauge);
        Objects.requireNonNull(admissionWaitingGauge);

        this.startedCounter = Counter.builder("onec.log.manager.exporters.started")
                .description("Total exporter start events")
                .register(registry);

        this.stoppedCounter = Counter.builder("onec.log.manager.exporters.stopped")
                .description("Total exporter stop events")
                .register(registry);

        this.errorCounter = Counter.builder("onec.log.manager.exporters.errors")
                .description("Total exporter error events")
                .register(registry);

        this.configReloadCounter = Counter.builder("onec.log.manager.config.reloads")
                .description("Total configuration reload events")
                .register(registry);

        Gauge.builder("onec.log.manager.exporters.active", activeExportersGauge)
                .description("Currently active exporters")
                .register(registry);

        Gauge.builder("onec.log.exporter.admission.waiting", admissionWaitingGauge)
                .description("Paths currently waiting for a work-admission slot")
                .register(registry);
    }

    public void recordExporterStarted() {
        startedCounter.increment();
    }

    public void recordExporterStopped() {
        stoppedCounter.increment();
    }

    public void recordExporterError() {
        errorCounter.increment();
    }

    public void recordConfigReload() {
        configReloadCounter.increment();
    }
}
