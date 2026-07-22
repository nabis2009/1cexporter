package com.onec.log.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public enum TransactionStatus {
    COMMITTED("Зафиксирована"),
    ROLLED_BACK("Отменена"),
    IN_PROCESS("Не завершена"),
    NONE("Нет транзакции");

    private static final Map<String, TransactionStatus> ALIASES = Map.of(
            "committed", COMMITTED,
            "rolledback", ROLLED_BACK,
            "inprocess", IN_PROCESS,
            "none", NONE
    );

    private final String value;

    TransactionStatus(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }

    public static Optional<TransactionStatus> fromValue(String value) {
        if (value == null || value.trim().isEmpty()) {
            return Optional.empty();
        }
        for (TransactionStatus status : TransactionStatus.values()) {
            if (status.value.equalsIgnoreCase(value) || status.name().equalsIgnoreCase(value)) {
                return Optional.of(status);
            }
        }
        TransactionStatus alias = ALIASES.get(value.toLowerCase(Locale.ROOT));
        return Optional.ofNullable(alias);
    }

    @JsonCreator
    static TransactionStatus forValue(String value) {
        return fromValue(value).orElseThrow(() ->
                new IllegalArgumentException("Unknown TransactionStatus value: " + value));
    }
}
