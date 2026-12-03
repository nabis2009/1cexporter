package com.onec.log.starter.validation;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Единственное место, где записано, какой формат {@code url} допустим для каждого типа хранилища.
 *
 * <p>Правило одно и то же в двух точках входа: файлы конфигурации проверяются
 * {@link ValidStorageConfig} на классах {@code OnecLog*Properties}, форма хранилища в UI —
 * {@code @ValidStorageUrl} на {@code StorageDto}. Раньше вторая точка валидировала одним правилом
 * все восемь типов, из-за чего документированная форма Logstash без порта не проходила через UI,
 * а {@code tcp://} принимался для ClickHouse и {@code jdbc:} для Loki.
 *
 * <p><b>Про ограничение централизации.</b> Атрибут аннотации требует inline-инициализатор из
 * константных выражений, поэтому {@code schemes = CLICKHOUSE_SCHEMES} языком не допускается —
 * аннотации могут ссылаться только на скалярные константы ({@link #JDBC}, {@link #TCP} и т.д.).
 * То есть матрица здесь и аннотации на properties физически остаются двумя списками. За то, что
 * они не разойдутся, отвечает {@code StorageUrlRulesSyncTest}: он читает {@code @ValidStorageConfig}
 * с каждого {@code OnecLog*Properties} рефлексией и сверяет со строками матрицы. Без этого теста
 * фасад был бы просто второй копией с лишним слоем абстракции.
 */
public final class StorageUrlRules {

    public static final String JDBC = "jdbc";
    public static final String TCP = "tcp";
    public static final String HTTP = "http";
    public static final String HTTPS = "https";

    /** Logstash — единственный бэкенд с дефолтным портом ({@code LogstashNode.DEFAULT_PORT} = 5044). */
    public static final boolean LOGSTASH_OPTIONAL_PORT = true;

    /**
     * Правило для одного типа хранилища.
     *
     * @param schemes      допустимые схемы; порядок значим — он попадает в текст ошибки
     * @param optionalPort можно ли опустить порт в бессхемном {@code host:port}
     * @param expectedForm человекочитаемый пример, который показывается пользователю при отказе
     */
    public record Rule(Set<String> schemes, boolean optionalPort, String expectedForm) {
        public Rule {
            // Копия + неизменяемая обёртка: правила лежат в общей статической карте, и без обёртки
            // любой вызывающий мог бы испортить набор схем сразу для всех.
            // Set.copyOf здесь не подходит — он теряет порядок обхода, а порядок значим: набор
            // попадает в текст ошибки, и у иммутабельного множества он ещё и рандомизируется на
            // каждый запуск JVM (SALT), то есть сообщение перестало бы быть стабильным.
            schemes = Collections.unmodifiableSet(new LinkedHashSet<>(schemes));
        }
    }

    private static final Rule HTTP_RULE =
            new Rule(orderedSet(HTTP, HTTPS), false, "http://host:port или https://host:port");

    /**
     * {@code file} в матрице отсутствует намеренно: у файлового хранилища {@code url} не
     * используется вовсе, за обязательность {@code outputDirectory} отвечает
     * {@code StorageService.validateRequiredFields}.
     */
    private static final Map<String, Rule> RULES = Map.of(
            "clickhouse", new Rule(orderedSet(JDBC), false,
                    "jdbc:clickhouse://host:port/db (также jdbc:ch://, jdbc:clickhouse:https://, jdbc:ch:https://)"),
            "elasticsearch", HTTP_RULE,
            "opensearch", HTTP_RULE,
            "loki", HTTP_RULE,
            "alloy", HTTP_RULE,
            "victorialogs", HTTP_RULE,
            "logstash", new Rule(orderedSet(TCP, HTTP, HTTPS), LOGSTASH_OPTIONAL_PORT,
                    "host:port (порт можно опустить — тогда 5044); также tcp://host:port "
                            + "и legacy-форма http(s)://host:port"));

    private StorageUrlRules() {
    }

    /**
     * Правило для типа хранилища.
     *
     * @return {@code null}, если тип неизвестен или {@code url} для него не проверяется
     *         ({@code file}) — вызывающий в обоих случаях пропускает проверку
     */
    public static Rule ruleFor(String type) {
        return type == null ? null : RULES.get(type.toLowerCase(Locale.ROOT));
    }

    /**
     * Проверяет {@code url} по правилу для указанного типа.
     *
     * <p>Пустой и {@code null} url считаются валидными — как и в {@link ValidUrl}. Обязательность
     * задаётся отдельно: для файлов конфигурации это {@link ValidStorageConfigValidator},
     * для UI — {@code StorageService.validateRequiredFields}.
     *
     * @return {@code true}, если проверять нечего или значение проходит правило типа
     */
    public static boolean isValid(String type, String url) {
        if (url == null || url.isBlank()) {
            return true;
        }
        Rule rule = ruleFor(type);
        if (rule == null) {
            return true;
        }
        return ValidUrlValidator.isValidUrl(url, rule.schemes(), rule.optionalPort());
    }

    /** Текст отказа, называющий ожидаемую форму, — иначе пользователь не знает, что чинить. */
    public static String violationMessage(String type) {
        Rule rule = ruleFor(type);
        if (rule == null) {
            return "url has an unexpected format";
        }
        return "url for storage type '" + type + "' must look like " + rule.expectedForm();
    }

    private static Set<String> orderedSet(String... schemes) {
        // LinkedHashSet, а не Set.of: набор попадает в текст ошибки, а порядок обхода
        // иммутабельного множества рандомизируется на каждый запуск JVM (SALT).
        return new LinkedHashSet<>(List.of(schemes));
    }
}
