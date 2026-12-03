package com.onec.log.starter.properties;

import com.onec.log.core.StorageType;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Query API configuration for searching exported event log items.
 */
@Getter
@Setter
@ToString
public class OnecLogQueryProperties {
    /**
     * Preferred storage backend for the Query API.
     * <p>
     * When set, the specified backend is used as the primary query service
     * (if the backend is enabled). Supported values: CLICKHOUSE, ELASTICSEARCH, OPENSEARCH.
     * LOGSTASH and LOKI are not supported because they have no
     * {@link com.onec.log.core.EventLogQueryService} implementation.
     * <p>
     * When not set ({@code null}), the fallback order is:
     * ClickHouse &gt; Elasticsearch &gt; OpenSearch.
     */
    private StorageType preferredStorage;

    @Min(value = 1, message = "circuitBreakerFailureThreshold must be at least 1")
    private int circuitBreakerFailureThreshold = 5;

    @Min(value = 1, message = "circuitBreakerWaitDurationSec must be at least 1")
    private int circuitBreakerWaitDurationSec = 30;

    @Min(value = 1, message = "circuitBreakerPermittedCallsInHalfOpen must be at least 1")
    private int circuitBreakerPermittedCallsInHalfOpen = 2;

    @Min(value = 0, message = "maxExportRecords must be non-negative (0 = unlimited)")
    private int maxExportRecords = 1_000_000;

    /**
     * Сколько выгрузок ({@code GET /api/events/export}) разрешено вести одновременно.
     *
     * <p>Выгрузка пишет ответ синхронно из потока Tomcat и живёт столько, сколько идёт обход
     * выборки — до {@link #maxExportRecords} записей пакетами по
     * {@code EventLogSearchCriteria.MAX_LIMIT}, то есть до тысячи последовательных запросов к
     * хранилищу. Без ограничения два десятка легитимных запросов роли {@code USER} занимают два
     * десятка потоков на минуты, а две сотни — весь пул по умолчанию, и сервер перестаёт отвечать
     * целиком, включая {@code /actuator/health}.
     *
     * <p>Ограничение поставлено на параллельность, а не на длительность, намеренно: бюджет времени
     * резал бы выгрузку всегда, делая штатную выгрузку миллиона записей невозможной, — та же
     * причина, по которой таймаут отвергнут в ADR-0001. Пул же зависит только от суммы
     * одновременных выгрузок, и один медленный запрос к хранилищу перестаёт быть угрозой.
     *
     * <p>{@code 0} — без ограничения; значение выбирается так, чтобы оставить потоки остальным
     * эндпоинтам, а не так, чтобы «хватило всем»: сверх лимита клиент получает {@code 503} с
     * {@code Retry-After} и может повторить запрос.
     */
    @Min(value = 0, message = "maxConcurrentExports must be non-negative (0 = unlimited)")
    private int maxConcurrentExports = 4;

    /**
     * Максимальное смещение {@code page * size} для {@code GET /api/events}.
     *
     * <p>Ограничивает deep pagination: смещение в миллиарды записей превращает один GET в очень
     * дорогой запрос к хранилищу, повторяемый сколько угодно раз, и доступно любому пользователю с
     * ролью {@code USER}.
     *
     * <p>Значения «0 = без ограничения» здесь намеренно нет, в отличие от {@code maxExportRecords}:
     * с ним проверка исчезала бы, а сужение {@code long} → {@code int} снова давало бы
     * отрицательное смещение. Поэтому {@code @Min(1)} — проверка срабатывает всегда и по построению
     * держит произведение в границах {@code int}.
     *
     * <p>Экспорта ({@code GET /api/events/export}) не касается: там смещение растёт шагами и
     * ограничено {@code maxExportRecords}.
     */
    @Min(value = 1, message = "maxSearchOffset must be at least 1")
    private int maxSearchOffset = 100_000;
}
