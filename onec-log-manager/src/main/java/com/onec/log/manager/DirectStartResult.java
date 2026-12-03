package com.onec.log.manager;

import java.util.Objects;

/**
 * Результат запуска прямого экспортёра ({@link ExportersManager#addDirectExporterWithOutcome}):
 * число поднятых экспортёров и причина отказа, если не поднялся ни один (#108).
 *
 * @param startedCount   сколько экспортёров реально запущено (0, если не поднялся ни один)
 * @param primaryOutcome {@link Outcome#STARTED}, если запущен хотя бы один экспортёр, иначе первая
 *                       причина, по которой старт был отклонён
 */
public record DirectStartResult(int startedCount, Outcome primaryOutcome) {

    /** Причина исхода попытки запуска экспортёра. */
    public enum Outcome {
        /** Экспортёр запущен. */
        STARTED,
        /** В каталоге инфобазы отсутствует файл {@code 1Cv8Log/1Cv8.lgf}. */
        LOG_NOT_FOUND,
        /** Ключ подавлен оператором ({@link ExportersManager#suppressExporter}). */
        SUPPRESSED,
        /** Экспортёр с таким ключом уже работает. */
        ALREADY_RUNNING,
        /** Не истекла пауза повторной попытки после предыдущего отказа. */
        RETRY_PAUSED,
        /** Пара {@code (storageId, dataBaseName)} уже занята другим экспортёром. */
        BINDING_CONFLICT,
        /** Исполнитель менеджера не запущен или уже остановлен. */
        EXECUTOR_UNAVAILABLE
    }

    public DirectStartResult {
        Objects.requireNonNull(primaryOutcome, "primaryOutcome must not be null");
        if (startedCount < 0) {
            throw new IllegalArgumentException("startedCount must be >= 0, got " + startedCount);
        }
    }

    /** {@code true}, если запущен хотя бы один экспортёр. */
    public boolean started() {
        return startedCount > 0;
    }
}
