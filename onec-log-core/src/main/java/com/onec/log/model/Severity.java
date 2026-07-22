package com.onec.log.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public enum Severity {
    INFORMATION("Информация"),
    WARNING("Предупреждение"),
    ERROR("Ошибка"),
    NOTE("Примечание");

    private static final Map<String, Severity> ALIASES = Map.of(
            "information", INFORMATION,
            "warning", WARNING,
            "error", ERROR,
            "note", NOTE
    );

    private final String value;

    Severity(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }

    public static Optional<Severity> fromValue(String value) {
        if (value == null || value.trim().isEmpty()) {
            return Optional.empty();
        }
        for (Severity severity : Severity.values()) {
            if (severity.value.equalsIgnoreCase(value) || severity.name().equalsIgnoreCase(value)) {
                return Optional.of(severity);
            }
        }
        Severity alias = ALIASES.get(value.toLowerCase(Locale.ROOT));
        return Optional.ofNullable(alias);
    }

    @JsonCreator
    static Severity forValue(String value) {
        return fromValue(value).orElseThrow(() ->
                new IllegalArgumentException("Unknown Severity value: " + value));
    }
}
