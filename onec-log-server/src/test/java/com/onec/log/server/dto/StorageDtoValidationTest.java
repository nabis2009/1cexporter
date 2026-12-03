package com.onec.log.server.dto;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class StorageDtoValidationTest {

    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            validator = factory.getValidator();
        }
    }

    /**
     * Документированная форма каждого типа проходит.
     *
     * <p>Logstash без порта — главный кейс: {@code CONFIGURATION.md} обещает «порт опущен → 5044»,
     * и до type-aware валидации это работало в файле конфигурации, но не в форме хранилища.
     */
    @ParameterizedTest(name = "{0} принимает {1}")
    @CsvSource({
            "clickhouse,    jdbc:clickhouse://localhost:8123/default",
            "clickhouse,    jdbc:ch://localhost:8123",
            "clickhouse,    jdbc:ch:https://localhost:8443/default",
            "elasticsearch, http://localhost:9200",
            "elasticsearch, https://elastic.example.com:9200",
            "opensearch,    https://localhost:9201",
            "loki,          http://localhost:3100",
            "alloy,         http://localhost:4318",
            "victorialogs,  http://localhost:9428",
            "logstash,      localhost:5044",
            "logstash,      logstash",
            "logstash,      tcp://localhost:5044",
            "logstash,      http://localhost:5044",
            "logstash,      '[::1]:5044'"
    })
    void documentedFormIsAccepted(String type, String url) {
        assertThat(validate(type, url)).isEmpty();
    }

    /**
     * Кросс-типовые формы отвергаются. До этой правки все они принимались одним правилом на восемь
     * типов, и пользователь узнавал об ошибке только на «Проверить подключение».
     */
    @ParameterizedTest(name = "{0} отвергает {1}")
    @CsvSource({
            "clickhouse,    tcp://ch.example.com:8123",
            "clickhouse,    http://localhost:8123",
            "clickhouse,    localhost:8123",
            "elasticsearch, jdbc:clickhouse://localhost:8123",
            "elasticsearch, tcp://localhost:9200",
            "loki,          jdbc:clickhouse://localhost:8123",
            "loki,          localhost:3100",
            "alloy,         tcp://localhost:4318",
            "victorialogs,  jdbc:ch://localhost:9428",
            "logstash,      jdbc:clickhouse://localhost:5044",
            "opensearch,    not-a-url"
    })
    void crossTypeFormIsRejected(String type, String url) {
        assertThat(validate(type, url))
                .isNotEmpty()
                .allMatch(v -> v.getPropertyPath().toString().equals("url"),
                        "ошибка должна быть привязана к полю url, иначе форма не подсветит ввод");
    }

    @Test
    void violationMessageNamesExpectedForm() {
        Set<ConstraintViolation<StorageDto>> violations = validate("clickhouse", "http://localhost:8123");
        assertThat(violations).isNotEmpty();
        assertThat(violations.iterator().next().getMessage())
                .as("сообщение обязано называть ожидаемую форму — иначе непонятно, что чинить")
                .contains("jdbc:clickhouse://");
    }

    /**
     * Обязательность url обеспечивается ниже, в {@code StorageService.validateRequiredFields}.
     * Дублировать её здесь значило бы выдавать две ошибки на одну причину — тест закрепляет это,
     * чтобы правило не «починили» через полгода.
     */
    @Test
    void blankUrlPassesValidation() {
        assertThat(validate("clickhouse", "")).isEmpty();
    }

    /** У файлового хранилища url не используется вовсе. */
    @Test
    void fileTypeIgnoresUrlEntirely() {
        assertThat(validate("file", "какой угодно мусор")).isEmpty();
    }

    /** За неизвестный тип отвечает {@code @Pattern} на поле type, а не правило url. */
    @Test
    void unknownTypeProducesOnlyTypeViolation() {
        assertThat(validate("mongodb", "mongodb://localhost:27017"))
                .isNotEmpty()
                .allMatch(v -> v.getPropertyPath().toString().equals("type"));
    }

    private static Set<ConstraintViolation<StorageDto>> validate(String type, String url) {
        return validator.validate(StorageDto.builder()
                .type(type)
                .name("test-storage")
                .url(url)
                .build());
    }
}
