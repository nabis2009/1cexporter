package com.onec.log.starter.validation;

import com.onec.log.starter.properties.OnecLogAlloyProperties;
import com.onec.log.starter.properties.OnecLogClickHouseProperties;
import com.onec.log.starter.properties.OnecLogElasticSearchProperties;
import com.onec.log.starter.properties.OnecLogLogstashProperties;
import com.onec.log.starter.properties.OnecLogLokiProperties;
import com.onec.log.starter.properties.OnecLogOpenSearchProperties;
import com.onec.log.starter.properties.OnecLogVictoriaLogsProperties;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Stream;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Держит матрицу {@link StorageUrlRules} и аннотации {@link ValidStorageConfig} на
 * {@code OnecLog*Properties} в одном состоянии.
 *
 * <p>Централизовать их полностью нельзя: атрибут аннотации требует inline-инициализатор из
 * константных выражений, поэтому {@code schemes = SOME_ARRAY_CONSTANT} языком не допускается, и
 * два списка физически остаются двумя. Этот тест — единственное, что мешает им разойтись: без
 * него фасад был бы просто второй копией с лишним слоем абстракции.
 */
class StorageUrlRulesSyncTest {

    static Stream<Arguments> storageTypes() {
        return Stream.of(
                Arguments.of("clickhouse", OnecLogClickHouseProperties.class),
                Arguments.of("elasticsearch", OnecLogElasticSearchProperties.class),
                Arguments.of("opensearch", OnecLogOpenSearchProperties.class),
                Arguments.of("loki", OnecLogLokiProperties.class),
                Arguments.of("alloy", OnecLogAlloyProperties.class),
                Arguments.of("victorialogs", OnecLogVictoriaLogsProperties.class),
                Arguments.of("logstash", OnecLogLogstashProperties.class));
    }

    @ParameterizedTest(name = "{0}: матрица StorageUrlRules совпадает с @ValidStorageConfig")
    @MethodSource("storageTypes")
    void matrixMatchesAnnotation(String type, Class<?> propertiesClass) {
        ValidStorageConfig annotation = propertiesClass.getAnnotation(ValidStorageConfig.class);
        assertThat(annotation)
                .as("%s должен быть помечен @ValidStorageConfig", propertiesClass.getSimpleName())
                .isNotNull();

        StorageUrlRules.Rule rule = StorageUrlRules.ruleFor(type);
        assertThat(rule)
                .as("в матрице StorageUrlRules нет строки для типа '%s'", type)
                .isNotNull();

        assertThat(rule.schemes())
                .as("схемы для '%s' разошлись: матрица и @ValidStorageConfig на %s",
                        type, propertiesClass.getSimpleName())
                .isEqualTo(new LinkedHashSet<>(List.of(annotation.schemes())));

        assertThat(rule.optionalPort())
                .as("optionalPort для '%s' разошёлся: матрица и @ValidStorageConfig на %s",
                        type, propertiesClass.getSimpleName())
                .isEqualTo(annotation.optionalPort());
    }

    @ParameterizedTest(name = "{0}: правило матрицы не пустое")
    @MethodSource("storageTypes")
    void everyRuleHasSchemesAndExpectedForm(String type, Class<?> ignored) {
        StorageUrlRules.Rule rule = StorageUrlRules.ruleFor(type);
        assertThat(rule.schemes()).isNotEmpty();
        assertThat(rule.expectedForm()).isNotBlank();
    }

    @org.junit.jupiter.api.Test
    void fileTypeHasNoRule() {
        // url у файлового хранилища не используется; обязательность outputDirectory проверяет
        // StorageService.validateRequiredFields, а не валидация url.
        assertThat(StorageUrlRules.ruleFor("file")).isNull();
        assertThat(StorageUrlRules.isValid("file", "какой угодно мусор")).isTrue();
    }

    @org.junit.jupiter.api.Test
    void unknownTypeIsSkipped() {
        // За неизвестный тип отвечает @Pattern на поле type; дублировать сообщение не нужно.
        assertThat(StorageUrlRules.isValid("mongodb", "mongodb://host")).isTrue();
        assertThat(StorageUrlRules.isValid(null, "http://host")).isTrue();
    }

    @org.junit.jupiter.api.Test
    void ruleSchemesAreImmutable() {
        // Правила лежат в общей статической карте: изменяемый набор испортил бы их для всех
        // вызывающих сразу.
        Set<String> schemes = StorageUrlRules.ruleFor("logstash").schemes();
        assertThatThrownBy(() -> schemes.add("ftp"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @org.junit.jupiter.api.Test
    void ruleSchemesKeepDeclarationOrder() {
        // Порядок идёт в текст ошибки; Set.of его рандомизирует на каждый запуск JVM.
        assertThat(StorageUrlRules.ruleFor("logstash").schemes())
                .containsExactly(StorageUrlRules.TCP, StorageUrlRules.HTTP, StorageUrlRules.HTTPS);
    }
}
