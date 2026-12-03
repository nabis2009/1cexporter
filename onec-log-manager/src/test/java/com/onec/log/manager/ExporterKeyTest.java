package com.onec.log.manager;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExporterKeyTest {

    @Test
    void toKey_WithStorageId_ReturnsCompositeKey() {
        var key = new ExporterKey("/path/to/db", "clickhouse-abc123");
        assertEquals("/path/to/db|clickhouse-abc123", key.toKey());
    }

    @Test
    void toKey_WithoutStorageId_ReturnsPath() {
        var key = new ExporterKey("/path/to/db", null);
        assertEquals("/path/to/db", key.toKey());
    }

    @Test
    void path_FromCompositeKey_ExtractsPath() {
        assertEquals("/path/to/db", ExporterKey.path("/path/to/db|clickhouse-abc123"));
    }

    @Test
    void path_FromPlainKey_ReturnsKeyAsIs() {
        assertEquals("/path/to/db", ExporterKey.path("/path/to/db"));
    }

    @Test
    void storageId_FromCompositeKey_ExtractsStorageId() {
        assertEquals("clickhouse-abc123", ExporterKey.storageId("/path/to/db|clickhouse-abc123"));
    }

    @Test
    void storageId_FromPlainKey_ReturnsNull() {
        assertNull(ExporterKey.storageId("/path/to/db"));
    }

    @Test
    void isComposite_WithSeparator_ReturnsTrue() {
        assertTrue(ExporterKey.isComposite("/path/to/db|clickhouse-abc123"));
    }

    @Test
    void isComposite_WithoutSeparator_ReturnsFalse() {
        assertFalse(ExporterKey.isComposite("/path/to/db"));
    }

    @Test
    void constructor_NullPath_ThrowsNpe() {
        assertThrows(NullPointerException.class, () -> new ExporterKey(null, null));
    }

    @Test
    void constructor_PathWithSeparator_ThrowsIae() {
        assertThrows(IllegalArgumentException.class,
                () -> new ExporterKey("/path|invalid", "storage"));
    }

    @Test
    void constructor_StorageIdWithSeparator_ThrowsIae() {
        assertThrows(IllegalArgumentException.class,
                () -> new ExporterKey("/path/to/db", "storage|invalid"));
    }

    @Test
    void roundTrip_CompositeKey() {
        var original = new ExporterKey("/path/to/db", "loki-xyz");
        String compositeKey = original.toKey();

        assertEquals(original.path(), ExporterKey.path(compositeKey));
        assertEquals(original.storageId(), ExporterKey.storageId(compositeKey));
        assertTrue(ExporterKey.isComposite(compositeKey));
    }

    @Test
    void roundTrip_PlainKey() {
        var original = new ExporterKey("/path/to/db", null);
        String plainKey = original.toKey();

        assertEquals(original.path(), ExporterKey.path(plainKey));
        assertNull(ExporterKey.storageId(plainKey));
        assertFalse(ExporterKey.isComposite(plainKey));
    }

    @Test
    void storageQualifier_IsDeterministicAndStable() {
        var a = new ExporterKey("/srv/1c/buh", "es-prod");
        var b = new ExporterKey("/srv/1c/buh", "es-prod");
        assertEquals(a.storageQualifier(), b.storageQualifier(),
                "qualifier must be stable across instances/restarts for the same key");
    }

    @Test
    void storageQualifier_HasFixedHexLength() {
        String qualifier = new ExporterKey("/srv/1c/buh", "es-prod").storageQualifier();
        assertEquals(ExporterKey.QUALIFIER_HEX_LENGTH, qualifier.length());
        assertTrue(qualifier.matches("[0-9a-f]+"), "qualifier must be lowercase hex, was: " + qualifier);
    }

    @Test
    void storageQualifier_DistinctPathsSameStorage_DifferAndIsolate() {
        // Core isolation scenario: two info bases with the same databaseName exporting to the SAME
        // storage backend (same storageId) — they differ only by info base path.
        var ib1 = new ExporterKey("/srv/1c/buh-A", "es-prod");
        var ib2 = new ExporterKey("/srv/1c/buh-B", "es-prod");
        assertNotEquals(ib1.storageQualifier(), ib2.storageQualifier(),
                "exporters sharing storageId+databaseName must still get distinct qualifiers by path");
    }

    @Test
    void storageQualifier_SamePathDifferentStorage_Differ() {
        var s1 = new ExporterKey("/srv/1c/buh", "es-prod");
        var s2 = new ExporterKey("/srv/1c/buh", "es-dr");
        assertNotEquals(s1.storageQualifier(), s2.storageQualifier());
    }

    @Test
    void storageQualifier_NullStorageId_IsSupportedAndDistinctFromEmpty() {
        String nullId = new ExporterKey("/srv/1c/buh", null).storageQualifier();
        assertEquals(ExporterKey.QUALIFIER_HEX_LENGTH, nullId.length());
        // null storageId hashes as path|"" — distinct from a path that also differs
        assertNotEquals(nullId, new ExporterKey("/srv/1c/other", null).storageQualifier());
    }

    @Test
    void covers_CompositeScope_CoversOnlyItself() {
        assertTrue(ExporterKey.covers("/srv/1c/buh|s1", "/srv/1c/buh|s1"));
        assertFalse(ExporterKey.covers("/srv/1c/buh|s1", "/srv/1c/buh|s2"));
        assertFalse(ExporterKey.covers("/srv/1c/buh|s1", "/srv/1c/buh"));
    }

    @Test
    void covers_PathScope_CoversThePathAndEveryCompositeKeyOfIt() {
        assertTrue(ExporterKey.covers("/srv/1c/buh", "/srv/1c/buh"));
        assertTrue(ExporterKey.covers("/srv/1c/buh", "/srv/1c/buh|s1"));
        // Путь-префикс — не тот же путь: иначе «Стоп» по /srv/1c/buh гасил бы и /srv/1c/buh-archive.
        assertFalse(ExporterKey.covers("/srv/1c/buh", "/srv/1c/buh-archive|s1"));
    }
}
