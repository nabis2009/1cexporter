package com.onec.log.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExportContextTest {

    @Test
    void shouldCreateWithValidFields() {
        var ctx = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);

        assertEquals("exp-1", ctx.exporterId());
        assertEquals("testDb", ctx.databaseName());
        assertEquals("file.lgp", ctx.lgpFile());
        assertEquals(StorageType.CLICKHOUSE, ctx.storageType());
    }

    @Test
    void shouldAllowNullLgpFile() {
        var ctx = new ExportContext("exp-1", "testDb", null, StorageType.CLICKHOUSE);

        assertNull(ctx.lgpFile());
    }

    @Test
    void shouldRejectNullExporterId() {
        assertThrows(NullPointerException.class,
                () -> new ExportContext(null, "testDb", null, StorageType.CLICKHOUSE));
    }

    @Test
    void shouldRejectNullDatabaseName() {
        assertThrows(NullPointerException.class,
                () -> new ExportContext("exp-1", null, null, StorageType.CLICKHOUSE));
    }

    @Test
    void shouldRejectNullStorageType() {
        assertThrows(NullPointerException.class,
                () -> new ExportContext("exp-1", "testDb", null, null));
    }

    @Test
    void shouldCreateCopyWithUpdatedLgpFile() {
        var original = new ExportContext("exp-1", "testDb", "old.lgp", StorageType.CLICKHOUSE);
        var updated = original.withLgpFile("new.lgp");

        assertEquals("new.lgp", updated.lgpFile());
        assertEquals("exp-1", updated.exporterId());
        assertEquals("testDb", updated.databaseName());
        assertEquals(StorageType.CLICKHOUSE, updated.storageType());
        assertEquals("old.lgp", original.lgpFile());
    }

    @Test
    void shouldCreateCopyWithNullLgpFile() {
        var original = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);
        var updated = original.withLgpFile(null);

        assertNull(updated.lgpFile());
    }

    @Test
    void shouldImplementEqualsAndHashCode() {
        var ctx1 = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);
        var ctx2 = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);

        assertEquals(ctx1, ctx2);
        assertEquals(ctx1.hashCode(), ctx2.hashCode());
    }

    @Test
    void shouldHaveReadableToString() {
        var ctx = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);

        String str = ctx.toString();
        assertTrue(str.contains("exp-1"));
        assertTrue(str.contains("testDb"));
        assertTrue(str.contains("file.lgp"));
        assertTrue(str.contains("CLICKHOUSE"));
    }
}
