package com.onec.log.starter.validation;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ValidUrlValidatorTest {

    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            validator = factory.getValidator();
        }
    }

    // --- Standard URL tests (http/https) ---

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "  ", "\t",
            "http://localhost",
            "http://localhost:9200",
            "http://localhost:9200/path",
            "https://elastic.example.com:9200",
            "https://10.0.0.1:9200",
            "http://host.docker.internal:9200"
    })
    void validHttpUrls(String url) {
        var bean = new HttpUrlBean(url);
        Set<ConstraintViolation<HttpUrlBean>> violations = validator.validate(bean);
        assertThat(violations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not-a-url",
            "ftp://host:21/path",
            "://missing-scheme",
            "http://",
            "just-text"
    })
    void invalidHttpUrls(String url) {
        var bean = new HttpUrlBean(url);
        Set<ConstraintViolation<HttpUrlBean>> violations = validator.validate(bean);
        assertThat(violations).hasSize(1);
    }

    // --- JDBC URL tests ---

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc:clickhouse://localhost:8123/default",
            "jdbc:clickhouse://10.0.0.1:8123/mydb",
            "jdbc:clickhouse://ch-cluster.example.com:8123/analytics",
            "jdbc:postgresql://localhost:5432/db",
            "jdbc:ch://localhost:8123/default",
            "jdbc:ch:https://localhost:8443/default",
            "jdbc:clickhouse:https://localhost:8443/mydb"
    })
    void validJdbcUrls(String url) {
        var bean = new JdbcUrlBean(url);
        Set<ConstraintViolation<JdbcUrlBean>> violations = validator.validate(bean);
        assertThat(violations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://localhost:8123",
            "not-a-jdbc-url",
            "jdbc:",
            "jdbc:clickhouse:",
            "clickhouse://localhost:8123"
    })
    void invalidJdbcUrls(String url) {
        var bean = new JdbcUrlBean(url);
        Set<ConstraintViolation<JdbcUrlBean>> violations = validator.validate(bean);
        assertThat(violations).hasSize(1);
    }

    // --- Mixed schemes test ---

    @Test
    void mixedSchemesAcceptsBothHttpAndJdbc() {
        var httpBean = new MixedUrlBean("http://localhost:9200");
        var jdbcBean = new MixedUrlBean("jdbc:clickhouse://localhost:8123/db");
        var invalidBean = new MixedUrlBean("ftp://host");

        assertThat(validator.validate(httpBean)).isEmpty();
        assertThat(validator.validate(jdbcBean)).isEmpty();
        assertThat(validator.validate(invalidBean)).hasSize(1);
    }

    // --- Test helper beans ---

    record HttpUrlBean(@ValidUrl String url) {}

    record JdbcUrlBean(@ValidUrl(schemes = "jdbc") String url) {}

    record MixedUrlBean(@ValidUrl(schemes = {"http", "https", "jdbc"}) String url) {}
}
