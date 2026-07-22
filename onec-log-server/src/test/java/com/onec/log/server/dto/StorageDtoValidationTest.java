package com.onec.log.server.dto;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    @ParameterizedTest
    @ValueSource(strings = {
            "http://localhost:9200",
            "https://elastic.example.com:9200",
            "jdbc:clickhouse://localhost:8123/default"
    })
    void validUrlsPassValidation(String url) {
        var dto = buildDto(url);
        Set<ConstraintViolation<StorageDto>> violations = validator.validate(dto);
        assertThat(violations).isEmpty();
    }

    @Test
    void invalidUrlProducesViolation() {
        var dto = buildDto("not-a-url");
        Set<ConstraintViolation<StorageDto>> violations = validator.validate(dto);
        assertThat(violations)
                .isNotEmpty()
                .anyMatch(v -> v.getPropertyPath().toString().equals("url"));
    }

    @Test
    void blankUrlPassesValidation() {
        var dto = buildDto("");
        Set<ConstraintViolation<StorageDto>> violations = validator.validate(dto);
        assertThat(violations).isEmpty();
    }

    private static StorageDto buildDto(String url) {
        return StorageDto.builder()
                .type("clickhouse")
                .name("test-storage")
                .url(url)
                .build();
    }
}
