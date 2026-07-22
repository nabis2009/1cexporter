package com.onec.log.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class ModelEnumsTest {

    @ParameterizedTest
    @CsvSource({
            "Информация, INFORMATION",
            "Предупреждение, WARNING",
            "Ошибка, ERROR",
            "Примечание, NOTE",
            "информация, INFORMATION",
            "ERROR, ERROR",
            "Information, INFORMATION",
            "Warning, WARNING",
            "Error, ERROR",
            "Note, NOTE"
    })
    void testSeverityFromValue(String input, Severity expected) {
        assertThat(Severity.fromValue(input).orElse(null)).isEqualTo(expected);
    }

    @Test
    void testSeverityFromValueNullEmpty() {
        assertThat(Severity.fromValue(null)).isEmpty();
        assertThat(Severity.fromValue("")).isEmpty();
        assertThat(Severity.fromValue("   ")).isEmpty();
        assertThat(Severity.fromValue("Unknown")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "Зафиксирована, COMMITTED",
            "Отменена, ROLLED_BACK",
            "Не завершена, IN_PROCESS",
            "Нет транзакции, NONE",
            "зафиксирована, COMMITTED",
            "Committed, COMMITTED",
            "RolledBack, ROLLED_BACK",
            "InProcess, IN_PROCESS",
            "None, NONE",
            "committed, COMMITTED"
    })
    void testTransactionStatusFromValue(String input, TransactionStatus expected) {
        assertThat(TransactionStatus.fromValue(input).orElse(null)).isEqualTo(expected);
    }

    @Test
    void testTransactionStatusFromValueNullEmpty() {
        assertThat(TransactionStatus.fromValue(null)).isEmpty();
        assertThat(TransactionStatus.fromValue("")).isEmpty();
        assertThat(TransactionStatus.fromValue("Unknown")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "0, NONE",
            "1, USERS",
            "5, METADATA",
            "9, UNKNOWN"
    })
    void testObjectTypeFromInt(int input, ObjectType expected) {
        assertThat(ObjectType.fromInt(input)).isEqualTo(expected);
    }

    @Test
    void testObjectTypeFromIntOutOfBounds() {
        assertThat(ObjectType.fromInt(-1)).isEqualTo(ObjectType.UNKNOWN);
        assertThat(ObjectType.fromInt(100)).isEqualTo(ObjectType.UNKNOWN);
    }

    @Test
    void testObjectTypeGetValue() {
        assertThat(ObjectType.NONE.getValue()).isZero();
        assertThat(ObjectType.USERS.getValue()).isEqualTo(1);
        assertThat(ObjectType.UNKNOWN.getValue()).isEqualTo(-1);
    }
}
