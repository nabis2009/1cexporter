package com.onec.log.model;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnumJacksonSerializationTest {

    private static final JsonMapper MAPPER = new JsonMapper();

    @ParameterizedTest
    @EnumSource(Severity.class)
    void severityShouldSerializeAsValue(Severity severity) throws JacksonException {
        String json = MAPPER.writeValueAsString(severity);
        assertThat(json).isEqualTo("\"" + severity.getValue() + "\"");
    }

    @Test
    void severityShouldSerializeAsRussianValue() throws JacksonException {
        assertThat(MAPPER.writeValueAsString(Severity.ERROR)).isEqualTo("\"Ошибка\"");
        assertThat(MAPPER.writeValueAsString(Severity.WARNING)).isEqualTo("\"Предупреждение\"");
        assertThat(MAPPER.writeValueAsString(Severity.INFORMATION)).isEqualTo("\"Информация\"");
        assertThat(MAPPER.writeValueAsString(Severity.NOTE)).isEqualTo("\"Примечание\"");
    }

    @ParameterizedTest
    @EnumSource(Severity.class)
    void severityShouldDeserializeFromValue(Severity severity) throws JacksonException {
        String json = "\"" + severity.getValue() + "\"";
        Severity deserialized = MAPPER.readValue(json, Severity.class);
        assertThat(deserialized).isEqualTo(severity);
    }

    @ParameterizedTest
    @EnumSource(Severity.class)
    void severityShouldRoundtrip(Severity severity) throws JacksonException {
        String json = MAPPER.writeValueAsString(severity);
        Severity deserialized = MAPPER.readValue(json, Severity.class);
        assertThat(deserialized).isEqualTo(severity);
    }

    @Test
    void severityShouldDeserializeFromRussianAndEnglishValues() throws JacksonException {
        assertThat(MAPPER.readValue("\"Ошибка\"", Severity.class)).isEqualTo(Severity.ERROR);
        assertThat(MAPPER.readValue("\"ошибка\"", Severity.class)).isEqualTo(Severity.ERROR);
        assertThat(MAPPER.readValue("\"Error\"", Severity.class)).isEqualTo(Severity.ERROR);
        assertThat(MAPPER.readValue("\"error\"", Severity.class)).isEqualTo(Severity.ERROR);
    }

    @ParameterizedTest
    @EnumSource(Severity.class)
    void severityShouldDeserializeFromEnumName(Severity severity) throws JacksonException {
        String json = "\"" + severity.name() + "\"";
        assertThat(MAPPER.readValue(json, Severity.class)).isEqualTo(severity);
    }

    @Test
    void severityShouldDeserializeNullToNull() throws JacksonException {
        Severity deserialized = MAPPER.readValue("null", Severity.class);
        assertThat(deserialized).isNull();
    }

    @ParameterizedTest
    @EnumSource(TransactionStatus.class)
    void transactionStatusShouldSerializeAsValue(TransactionStatus status) throws JacksonException {
        String json = MAPPER.writeValueAsString(status);
        assertThat(json).isEqualTo("\"" + status.getValue() + "\"");
    }

    @Test
    void transactionStatusShouldSerializeAsRussianValue() throws JacksonException {
        assertThat(MAPPER.writeValueAsString(TransactionStatus.COMMITTED)).isEqualTo("\"Зафиксирована\"");
        assertThat(MAPPER.writeValueAsString(TransactionStatus.ROLLED_BACK)).isEqualTo("\"Отменена\"");
        assertThat(MAPPER.writeValueAsString(TransactionStatus.IN_PROCESS)).isEqualTo("\"Не завершена\"");
        assertThat(MAPPER.writeValueAsString(TransactionStatus.NONE)).isEqualTo("\"Нет транзакции\"");
    }

    @ParameterizedTest
    @EnumSource(TransactionStatus.class)
    void transactionStatusShouldDeserializeFromValue(TransactionStatus status) throws JacksonException {
        String json = "\"" + status.getValue() + "\"";
        TransactionStatus deserialized = MAPPER.readValue(json, TransactionStatus.class);
        assertThat(deserialized).isEqualTo(status);
    }

    @ParameterizedTest
    @EnumSource(TransactionStatus.class)
    void transactionStatusShouldRoundtrip(TransactionStatus status) throws JacksonException {
        String json = MAPPER.writeValueAsString(status);
        TransactionStatus deserialized = MAPPER.readValue(json, TransactionStatus.class);
        assertThat(deserialized).isEqualTo(status);
    }

    @Test
    void transactionStatusShouldDeserializeFromRussianAndEnglishValues() throws JacksonException {
        assertThat(MAPPER.readValue("\"Зафиксирована\"", TransactionStatus.class)).isEqualTo(TransactionStatus.COMMITTED);
        assertThat(MAPPER.readValue("\"зафиксирована\"", TransactionStatus.class)).isEqualTo(TransactionStatus.COMMITTED);
        assertThat(MAPPER.readValue("\"Committed\"", TransactionStatus.class)).isEqualTo(TransactionStatus.COMMITTED);
        assertThat(MAPPER.readValue("\"committed\"", TransactionStatus.class)).isEqualTo(TransactionStatus.COMMITTED);
    }

    @ParameterizedTest
    @EnumSource(TransactionStatus.class)
    void transactionStatusShouldDeserializeFromEnumName(TransactionStatus status) throws JacksonException {
        String json = "\"" + status.name() + "\"";
        assertThat(MAPPER.readValue(json, TransactionStatus.class)).isEqualTo(status);
    }

    @Test
    void severityShouldThrowOnUnknownValue() {
        assertThatThrownBy(() -> MAPPER.readValue("\"UnknownSeverity\"", Severity.class))
                .isInstanceOf(JacksonException.class);
    }

    @Test
    void transactionStatusShouldThrowOnUnknownValue() {
        assertThatThrownBy(() -> MAPPER.readValue("\"UnknownStatus\"", TransactionStatus.class))
                .isInstanceOf(JacksonException.class);
    }
}
