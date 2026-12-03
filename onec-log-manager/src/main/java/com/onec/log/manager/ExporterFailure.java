package com.onec.log.manager;

import com.onec.log.core.util.CredentialMasker;

import java.time.Instant;
import java.util.Objects;

/**
 * Отказ экспортёра: причина, по которой конкретный экспортёр не переносит события прямо сейчас.
 *
 * <p>Отличается от простоя (экспортировать нечего) и от ожидания очереди (работа есть, но не
 * начата): при отказе работа есть и не идёт. Факт принадлежит {@link ExportersManager}, живёт в
 * его памяти под композитным ключом экспортёра и наружу отдаётся
 * {@link ExportersManager#getExporterFailures()} — см. {@code docs/adr/0004-exporter-failure-owned-by-manager-not-registry.md}.
 *
 * <p>Отдельного поля под класс исключения нет: он уже в {@link #reason()}.
 *
 * <p><b>Имя информационной базы лежит здесь, а не добывается по ключу.</b> У экспортёра, чей цикл
 * вышел (отказ разрешения конфигурации), {@link ExportersManager} уже вычистил карту имён, и
 * единственный оставшийся путь — basename пути инфобазы, у кластера 1С это UUID каталога. Строка
 * на дашборде переименовывалась бы из «Бухгалтерия» в «e2f1…» ровно в момент поломки, а состояние
 * сервера, ключуемое именем (время последнего экспорта), переставало бы находиться. Запись —
 * единственное, что переживает выход цикла, поэтому имя едет в ней: один писатель
 * ({@link ExportersManager#recordExporterFailure}, где имя в области видимости) и время жизни, совпадающее с
 * отказом по построению.
 *
 * <p><b>{@link #reason()} не замаскирован.</b> Он несёт сообщение исключения как есть, а сообщение
 * отказа хранилища может содержать строку подключения с паролем. Наружу отдаётся
 * {@link #maskedReason()} — на всех HTTP-поверхностях, включая закрытые ролью ADMIN; сырой текст
 * остаётся только для лога.
 *
 * @param databaseName        имя информационной базы на момент последней неуспешной попытки
 * @param reason              текст последней неуспешной попытки
 * @param since               момент начала текущей серии неуспешных попыток
 * @param lastAttempt         момент последней неуспешной попытки
 * @param consecutiveFailures число неуспешных попыток подряд, не меньше единицы
 */
public record ExporterFailure(String databaseName, String reason, Instant since, Instant lastAttempt,
                              int consecutiveFailures) {

    public ExporterFailure {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
        Objects.requireNonNull(since, "since must not be null");
        Objects.requireNonNull(lastAttempt, "lastAttempt must not be null");
        if (consecutiveFailures < 1) {
            throw new IllegalArgumentException("consecutiveFailures must be >= 1, got " + consecutiveFailures);
        }
    }

    /**
     * Причина, пригодная к выдаче наружу: {@link #reason()} без учётных данных.
     *
     * <p>Метод, а не обязанность вызывающего: безопасный путь обязан быть путём по умолчанию.
     * Забытый вызов {@link CredentialMasker} на одной из поверхностей — это утёкший пароль, а не
     * мелкая небрежность (ADR-0004).
     *
     * <p>Маскируется и там, где читает только ADMIN ({@code /api/exporters}), а не только там, где
     * открыт USER ({@code /api/status}). Тело HTTP-ответа оседает в HAR-файлах, скриншотах и
     * тикетах, и правило «наружу — только замаскированное» проще держать, чем правило, зависящее от
     * роли; к тому же оба экрана обязаны показывать про один экспортёр один и тот же текст.
     */
    public String maskedReason() {
        return CredentialMasker.mask(reason);
    }
}
