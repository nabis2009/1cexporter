package com.onec.log.manager;

/**
 * Источник значений гейджей менеджера экспортёров для {@link ManagerMetrics}.
 *
 * <p>Заменяет позиционные {@code Supplier<Number>}: каждый гейдж привязывается по имени метода,
 * поэтому перепутать их местами невозможно, а добавление нового гейджа не плодит перегрузок
 * конструктора (#105).
 */
public interface ManagerGaugeSource {

    /** Число активных экспортёров ({@code onec.log.manager.exporters.active}). */
    int activeExporters();

    /** Число путей, ожидающих слота допуска ({@code onec.log.exporter.admission.waiting}). */
    int admissionWaiting();

    /** Число экспортёров в отказе ({@code onec.log.manager.exporters.failing}, ADR-0004). */
    int failingExporters();

    /**
     * Число наблюдателей кластеров, у которых последнее чтение {@code 1CV8Clst.lst}
     * завершилось ошибкой ({@code onec.log.manager.watchers.read.failed}, #162).
     */
    int failingReadWatchers();
}
