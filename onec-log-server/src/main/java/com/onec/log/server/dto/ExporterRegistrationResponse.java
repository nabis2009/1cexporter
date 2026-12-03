package com.onec.log.server.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * Регистрация экспортёра в ответе {@code /api/exporters}: поля намерения из
 * {@link ExporterRegistrationDto} плюс то, что сервер о ней наблюдает, — выведенный статус и отказы
 * её экспортёров.
 *
 * <p><b>Отдельный тип, а не расширение {@link ExporterRegistrationDto}.</b> Тот целиком
 * сериализуется в {@code exporters.json}, и клиент API, отправивший полученное обратно в PUT, унёс бы
 * наблюдение в файл (ADR-0004 п. 2). PUT привязывает тело к {@link ExporterRegistrationDto}, поэтому
 * {@link #failures()} туда не доезжает по построению.
 *
 * <p><b>Плоский, а не обёртка:</b> потребители {@code /api/exporters} читают {@code id},
 * {@code folder}, {@code status} на верхнем уровне. Регистрация разворачивается целиком
 * ({@link JsonUnwrapped}), а не переписывается поле за полем: новое поле регистрации попадает в
 * ответ само, как попадало до появления этого типа, когда список отдавал хранимый DTO.
 *
 * @param registration регистрация, у которой {@code status} уже заменён выведенным — сводкой
 *                     состояния её экспортёров (см. {@code GLOSSARY.md}), а не значением из файла
 * @param failures     отказы экспортёров регистрации, по имени базы, затем по ключу. Непустой список
 *                     означает {@code ERROR}; обратное неверно — несостоявшийся запуск регистрации
 *                     записан в реестр как {@code ERROR}, а экспортёров за ним нет, и причины тоже
 */
public record ExporterRegistrationResponse(@JsonUnwrapped ExporterRegistrationDto registration,
                                           List<Failure> failures) {

    /**
     * Отказ одного экспортёра регистрации.
     *
     * @param key                 композитный ключ экспортёра (или идентификатор регистрации при
     *                            синхронном отказе запуска до появления экспортёров)
     * @param databaseName        имя информационной базы
     * @param reason              причина без учётных данных — тот же текст, что в {@code /api/status}
     * @param since               момент начала текущей серии неуспешных попыток (UTC, ISO-8601),
     *                            или {@code null}, если недоступен (#98)
     * @param consecutiveFailures число неуспешных попыток подряд, или {@code null}, если недоступно (#98)
     */
    public record Failure(String key,
                          String databaseName,
                          String reason,
                          @Nullable Instant since,
                          @Nullable Integer consecutiveFailures) {

        public Failure(String key, String databaseName, String reason) {
            this(key, databaseName, reason, null, null);
        }
    }

    /**
     * Представление регистрации с выведенным статусом.
     *
     * @param registration регистрация из реестра; не меняется — статус подставляется в копию
     * @param status       статус регистрации
     * @param failures     отказы её экспортёров, уже упорядоченные
     * @return представление для ответа
     */
    public static ExporterRegistrationResponse of(ExporterRegistrationDto registration, String status,
                                                  List<Failure> failures) {
        return new ExporterRegistrationResponse(registration.toBuilder().status(status).build(),
                List.copyOf(failures));
    }
}
