package com.onec.log.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for {@link StorageType#fromString(String)}.
 */
class StorageTypeTest {

    private final Locale originalDefault = Locale.getDefault();

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(originalDefault);
    }

    @Test
    void parsesKnownNamesCaseInsensitively() {
        assertEquals(StorageType.FILE, StorageType.fromString("file"));
        assertEquals(StorageType.CLICKHOUSE, StorageType.fromString("ClickHouse"));
    }

    /**
     * Red without the fix on {@code StorageType.fromString}: {@code toUpperCase()} without a locale
     * maps {@code "file"} to {@code "FİLE"} under tr_TR (dotted capital I), so {@code valueOf} threw.
     */
    @Test
    void parsesNamesUnderTurkishDefaultLocale() {
        // Process-wide state, restored in @AfterEach. Safe only while this module runs its tests
        // sequentially: there is no junit-platform.properties and surefire configures no parallelism.
        // If parallel execution is ever switched on, this test starts breaking its neighbours
        // non-reproducibly and must move to a @ResourceLock or an isolated fork.
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));

        assertEquals(StorageType.FILE, StorageType.fromString("file"));
        assertEquals(StorageType.VICTORIALOGS, StorageType.fromString("victorialogs"));
    }

    @Test
    void rejectsUnknownNullAndEmpty() {
        assertThrows(IllegalArgumentException.class, () -> StorageType.fromString("kafka"));
        assertThrows(IllegalArgumentException.class, () -> StorageType.fromString(null));
        assertThrows(IllegalArgumentException.class, () -> StorageType.fromString(""));
    }
}
