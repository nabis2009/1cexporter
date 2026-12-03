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

    /**
     * Все метрики менеджера через именованный источник гейджей ({@link ManagerGaugeSource}).
     *
     * <p>Регистрирует все счётчики и гейджи менеджера, включая {@code onec.log.manager.exporters.failing}
     * (ADR-0004) и {@code onec.log.manager.watchers.read.failed} (#162). Тегов у этих гейджей нет:
     * имя экспортёра, текст причины или путь каталога дали бы неограниченную кардинальность и утечку
     * путей ФС (#103).
     *
     * @param registry реестр Micrometer
     * @param source   именованный источник значений гейджей (например, {@link ExportersManager})
     */
    public ManagerMetrics(MeterRegistry registry, ManagerGaugeSource source) {
        this(checkedSource(registry, source),
                source::activeExporters,
                source::admissionWaiting,
                source::failingExporters,
                source::failingReadWatchers);
    }

    /**
     * @deprecated Используйте {@link #ManagerMetrics(MeterRegistry, ManagerGaugeSource)}.
     *             Прежняя перегрузка не регистрирует {@code exporters.failing} и
     *             {@code watchers.read.failed}, чтобы алерт {@code > 0} не молчал на синтетическом нуле.
     */
    @Deprecated(since = "2.9.0")
    public ManagerMetrics(MeterRegistry registry, Supplier<Number> activeExportersGauge) {
        this(registry, activeExportersGauge, () -> 0);
    }

    /**
     * @deprecated Используйте {@link #ManagerMetrics(MeterRegistry, ManagerGaugeSource)}.
     *             Прежняя перегрузка не регистрирует {@code exporters.failing} и
     *             {@code watchers.read.failed}, чтобы алерт {@code > 0} не молчал на синтетическом нуле.
     */
    @Deprecated(since = "2.9.0")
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

    /**
     * Все метрики менеджера, включая гейдж {@code onec.log.manager.exporters.failing} — число
     * экспортёров в отказе.
     *
     * <p>Этот гейдж регистрирует только эта перегрузка и перегрузки выше. Прежние не подставляют
     * вместо поставщика ноль, как для {@code admission.waiting}: на отказы ставят алерт {@code > 0},
     * и ноль, который никто не считал, заставил бы его молчать вечно, а отсутствие гейджа видно
     * через {@code absent()}.
     *
     * <p>Тегов у гейджа нет: имя экспортёра или текст причины в теге — неограниченная
     * кардинальность (ADR-0004). Кто именно в отказе, показывает {@code /api/status}.
     *
     * @param failingExportersGauge число экспортёров в отказе
     * @deprecated Используйте {@link #ManagerMetrics(MeterRegistry, ManagerGaugeSource)}.
     */
    @Deprecated(since = "2.9.0")
    public ManagerMetrics(MeterRegistry registry, Supplier<Number> activeExportersGauge,
                          Supplier<Number> admissionWaitingGauge, Supplier<Number> failingExportersGauge) {
        // Проверка — в аргументе делегирования, а не инструкцией перед this(...): после делегирования
        // null-поставщик уронил бы конструктор, когда остальные метры уже лежат в реестре, а
        // инструкцию перед this(...) (JEP 513) не разбирает Checkstyle на сервере SonarQube — падает
        // весь анализ.
        this(checkedAhead(registry, failingExportersGauge), activeExportersGauge, admissionWaitingGauge);

        Gauge.builder("onec.log.manager.exporters.failing", failingExportersGauge)
                .description("Exporters currently failing: work is pending but not progressing")
                .register(registry);
    }

    /**
     * Все метрики менеджера, включая гейдж {@code onec.log.manager.watchers.read.failed} — число
     * наблюдателей кластеров, у которых последнее чтение {@code 1CV8Clst.lst} завершилось ошибкой (#162).
     *
     * <p>Регистрируется только этой перегрузкой и {@link #ManagerMetrics(MeterRegistry, ManagerGaugeSource)}
     * по той же причине, что и {@code exporters.failing}: на гейдж ставится алерт {@code > 0}, и
     * синтетический ноль заставил бы его молчать вечно. Тегов нет: путь каталога — неограниченная
     * кардинальность и утечка путей ФС (#103).
     *
     * @param clusterReadFailedGauge число наблюдателей с ошибкой последнего чтения {@code 1CV8Clst.lst}
     * @deprecated Используйте {@link #ManagerMetrics(MeterRegistry, ManagerGaugeSource)}.
     */
    @Deprecated(since = "2.9.0")
    public ManagerMetrics(MeterRegistry registry, Supplier<Number> activeExportersGauge,
                          Supplier<Number> admissionWaitingGauge, Supplier<Number> failingExportersGauge,
                          Supplier<Number> clusterReadFailedGauge) {
        this(checkedAhead(registry, clusterReadFailedGauge), activeExportersGauge,
                admissionWaitingGauge, failingExportersGauge);

        Gauge.builder("onec.log.manager.watchers.read.failed", clusterReadFailedGauge)
                .description("Cluster folder watchers whose last 1CV8Clst.lst read failed")
                .register(registry);
    }

    private static MeterRegistry checkedSource(MeterRegistry registry, ManagerGaugeSource source) {
        Objects.requireNonNull(registry, "registry must not be null");
        Objects.requireNonNull(source, "source must not be null");
        return registry;
    }

    private static MeterRegistry checkedAhead(MeterRegistry registry, Supplier<Number> supplier) {
        Objects.requireNonNull(supplier);
        return registry;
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
