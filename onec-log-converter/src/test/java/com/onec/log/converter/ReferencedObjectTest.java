package com.onec.log.converter;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReferencedObjectTest {

    @Test
    void shouldDefaultNullUuidToEmpty() {
        var ref = new ReferencedObject(null, "value");

        assertEquals("", ref.uuid());
        assertEquals("value", ref.value());
    }

    @Test
    void shouldDefaultNullValueToEmpty() {
        var ref = new ReferencedObject("uuid", null);

        assertEquals("uuid", ref.uuid());
        assertEquals("", ref.value());
    }

    @Test
    void shouldDefaultBothNullsToEmpty() {
        var ref = new ReferencedObject(null, null);

        assertEquals("", ref.uuid());
        assertEquals("", ref.value());
    }

    @Test
    void shouldPreserveNonNullValues() {
        var ref = new ReferencedObject("test-uuid", "test-value");

        assertEquals("test-uuid", ref.uuid());
        assertEquals("test-value", ref.value());
    }
}
