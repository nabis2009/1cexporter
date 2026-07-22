package com.onec.log.exporter.logstash;

import com.onec.log.exporter.auth.AuthenticationType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LogstashAuthenticationTypeTest {

    @ParameterizedTest
    @CsvSource({
        "0, NONE",
        "1, BASIC",
        "2, API_KEY",
        "3, BEARER"
    })
    void fromInt_shouldReturnCorrectType(int value, AuthenticationType expected) {
        assertEquals(expected, AuthenticationType.fromInt(value));
    }

    @Test
    void fromInt_shouldThrowForUnknownValue() {
        IllegalArgumentException ex = assertThrows(
            IllegalArgumentException.class,
            () -> AuthenticationType.fromInt(99)
        );
        assertEquals("Unknown AuthenticationType: 99", ex.getMessage());
    }

    @Test
    void getValue_shouldReturnCorrectValue() {
        assertEquals(0, AuthenticationType.NONE.getValue());
        assertEquals(1, AuthenticationType.BASIC.getValue());
        assertEquals(2, AuthenticationType.API_KEY.getValue());
        assertEquals(3, AuthenticationType.BEARER.getValue());
    }
}
