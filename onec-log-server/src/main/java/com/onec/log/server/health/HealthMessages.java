package com.onec.log.server.health;

import com.onec.log.core.util.CredentialMasker;

/**
 * Подготовка текстов ошибок к публикации в {@code /actuator/health} и к записи в лог.
 *
 * <p>Хелпер общий на все базы health-индикаторов намеренно. Их три —
 * {@link AbstractClientHealthIndicator}, {@link AbstractHttpHealthIndicator} и
 * {@link AbstractCursorHealthIndicator}, — и они не связаны наследованием, поэтому маскирование
 * приходилось бы дублировать в каждой. Раньше оно было вообще в одном подклассе
 * ({@code ClickHouseHealthIndicator}), а Elasticsearch, OpenSearch, Loki, Alloy и VictoriaLogs
 * публиковали сообщения драйверов как есть — вместе со строкой подключения, логином и паролем,
 * — в эндпоинте, который открыт анонимно ради Docker HEALTHCHECK.
 *
 * <p>Отдельный класс, а не protected-метод в одной из баз: так четвёртая база не сможет
 * «забыть» про маскирование, просто не унаследовав его.
 */
final class HealthMessages {

    private HealthMessages() {
    }

    /**
     * @param message исходный текст исключения, может быть {@code null}
     * @return текст с замаскированными учётными данными, либо {@code "Unknown error"}
     */
    static String sanitize(String message) {
        return message != null ? CredentialMasker.mask(message) : "Unknown error";
    }
}
