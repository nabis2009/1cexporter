package com.onec.log.exporter;

import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MdcContextManagerTest {

    @AfterEach
    void cleanUp() {
        MDC.clear();
    }

    @Test
    void shouldApplyContextToMdc() {
        var ctx = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);

        MdcContextManager.applyToMdc(ctx);

        assertEquals("exp-1", MDC.get(MdcContextManager.KEY_EXPORTER_ID));
        assertEquals("testDb", MDC.get(MdcContextManager.KEY_DATABASE_NAME));
        assertEquals("file.lgp", MDC.get(MdcContextManager.KEY_LGP_FILE));
        assertEquals("clickhouse", MDC.get(MdcContextManager.KEY_STORAGE_TYPE));
    }

    @Test
    void shouldNotSetLgpFileWhenNull() {
        var ctx = new ExportContext("exp-1", "testDb", null, StorageType.CLICKHOUSE);

        MdcContextManager.applyToMdc(ctx);

        assertNull(MDC.get(MdcContextManager.KEY_LGP_FILE));
        assertEquals("exp-1", MDC.get(MdcContextManager.KEY_EXPORTER_ID));
    }

    @Test
    void shouldRemoveStaleLgpFileWhenNewContextHasNull() {
        var ctxWithFile = new ExportContext("exp-1", "testDb", "old.lgp", StorageType.CLICKHOUSE);
        MdcContextManager.applyToMdc(ctxWithFile);
        assertEquals("old.lgp", MDC.get(MdcContextManager.KEY_LGP_FILE));

        var ctxWithoutFile = new ExportContext("exp-1", "testDb", null, StorageType.CLICKHOUSE);
        MdcContextManager.applyToMdc(ctxWithoutFile);

        assertNull(MDC.get(MdcContextManager.KEY_LGP_FILE));
    }

    @Test
    void shouldClearMdc() {
        var ctx = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);
        MdcContextManager.applyToMdc(ctx);
        MdcContextManager.setPhase("replay");

        MdcContextManager.clearMdc();

        assertNull(MDC.get(MdcContextManager.KEY_EXPORTER_ID));
        assertNull(MDC.get(MdcContextManager.KEY_DATABASE_NAME));
        assertNull(MDC.get(MdcContextManager.KEY_LGP_FILE));
        assertNull(MDC.get(MdcContextManager.KEY_STORAGE_TYPE));
        assertNull(MDC.get(MdcContextManager.KEY_PHASE));
    }

    @Test
    void shouldSetAndClearPhase() {
        MdcContextManager.setPhase("spill");
        assertEquals("spill", MDC.get(MdcContextManager.KEY_PHASE));

        MdcContextManager.clearPhase();
        assertNull(MDC.get(MdcContextManager.KEY_PHASE));
    }

    @Test
    void shouldSetAndClearStorageType() {
        MdcContextManager.setStorageType("clickhouse");
        assertEquals("clickhouse", MDC.get(MdcContextManager.KEY_STORAGE_TYPE));

        MdcContextManager.clearStorageType();
        assertNull(MDC.get(MdcContextManager.KEY_STORAGE_TYPE));
    }

    @Test
    void shouldUpdateLgpFile() {
        MdcContextManager.updateLgpFile("new.lgp");

        assertEquals("new.lgp", MDC.get(MdcContextManager.KEY_LGP_FILE));
    }

    @Test
    void shouldRemoveLgpFileWhenNull() {
        MDC.put(MdcContextManager.KEY_LGP_FILE, "old.lgp");

        MdcContextManager.updateLgpFile(null);

        assertNull(MDC.get(MdcContextManager.KEY_LGP_FILE));
    }

    @Test
    void shouldRunWithContextAndCleanUp() {
        var ctx = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);

        MdcContextManager.runWithContext(ctx, () -> {
            assertEquals("exp-1", MDC.get(MdcContextManager.KEY_EXPORTER_ID));
            assertEquals("testDb", MDC.get(MdcContextManager.KEY_DATABASE_NAME));
        });

        assertNull(MDC.get(MdcContextManager.KEY_EXPORTER_ID));
        assertNull(MDC.get(MdcContextManager.KEY_DATABASE_NAME));
    }

    @Test
    void shouldCleanMdcEvenOnException() {
        var ctx = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);

        assertThrows(RuntimeException.class, () ->
                MdcContextManager.runWithContext(ctx, () -> {
                    throw new RuntimeException("test error");
                }));

        assertNull(MDC.get(MdcContextManager.KEY_EXPORTER_ID));
    }

    @Test
    void shouldRejectNullContext() {
        assertThrows(NullPointerException.class,
                () -> MdcContextManager.applyToMdc(null));
        assertThrows(NullPointerException.class,
                () -> MdcContextManager.runWithContext(null, () -> {}));
    }

    @Test
    void shouldRejectNullTask() {
        var ctx = new ExportContext("exp-1", "testDb", null, StorageType.CLICKHOUSE);
        assertThrows(NullPointerException.class,
                () -> MdcContextManager.runWithContext(ctx, null));
    }

    @Test
    void shouldPropagateMdcToVirtualThreadViaRunWithContext() throws InterruptedException {
        var ctx = new ExportContext("exp-1", "testDb", "file.lgp", StorageType.CLICKHOUSE);
        var latch = new CountDownLatch(1);
        var capturedId = new AtomicReference<String>();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> MdcContextManager.runWithContext(ctx, () -> {
                capturedId.set(MDC.get(MdcContextManager.KEY_EXPORTER_ID));
                latch.countDown();
            }));

            assertTrue(latch.await(5, TimeUnit.SECONDS));
            assertEquals("exp-1", capturedId.get());
        }
    }

    @Test
    void shouldPropagateMdcViaRunWithMdc() throws Exception {
        MDC.put(MdcContextManager.KEY_EXPORTER_ID, "exp-1");
        MDC.put(MdcContextManager.KEY_DATABASE_NAME, "testDb");
        var capturedId = new AtomicReference<String>();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            MdcContextManager.runWithMdc(() -> {
                capturedId.set(MDC.get(MdcContextManager.KEY_EXPORTER_ID));
            }, executor).get(5, TimeUnit.SECONDS);
        }

        assertEquals("exp-1", capturedId.get());
    }

    @Test
    void shouldPropagateMdcViaSupplyWithMdc() throws Exception {
        MDC.put(MdcContextManager.KEY_EXPORTER_ID, "exp-2");

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String result = MdcContextManager.supplyWithMdc(
                    () -> MDC.get(MdcContextManager.KEY_EXPORTER_ID),
                    executor
            ).get(5, TimeUnit.SECONDS);

            assertEquals("exp-2", result);
        }
    }

    @Test
    void shouldRestoreMdcAfterRunWithMdc() throws Exception {
        MDC.put(MdcContextManager.KEY_EXPORTER_ID, "original");

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            MdcContextManager.runWithMdc(() -> {
                MDC.put(MdcContextManager.KEY_PHASE, "extra");
            }, executor).get(5, TimeUnit.SECONDS);
        }

        assertEquals("original", MDC.get(MdcContextManager.KEY_EXPORTER_ID));
    }

    @Test
    void shouldClearMdcWhenCallerHadNoMdc() throws Exception {
        // Caller has no MDC
        MDC.clear();
        var mdcAfterRun = new AtomicReference<String>();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            MdcContextManager.runWithMdc(() -> {
                MDC.put("temp", "value");
                mdcAfterRun.set(MDC.get("temp"));
            }, executor).get(5, TimeUnit.SECONDS);
        }

        assertEquals("value", mdcAfterRun.get());
    }

    @Test
    void callWithMdcAppliesSnapshotAndRestoresPreviousContext() {
        MDC.put(MdcContextManager.KEY_EXPORTER_ID, "foreign-exp");
        MDC.put(MdcContextManager.KEY_DATABASE_NAME, "foreign-db");

        var snapshot = java.util.Map.of(
                MdcContextManager.KEY_EXPORTER_ID, "session-exp",
                MdcContextManager.KEY_DATABASE_NAME, "session-db"
        );

        String observed = MdcContextManager.callWithMdc(snapshot,
                () -> MDC.get(MdcContextManager.KEY_EXPORTER_ID) + "/" + MDC.get(MdcContextManager.KEY_DATABASE_NAME));

        assertEquals("session-exp/session-db", observed);
        assertEquals("foreign-exp", MDC.get(MdcContextManager.KEY_EXPORTER_ID));
        assertEquals("foreign-db", MDC.get(MdcContextManager.KEY_DATABASE_NAME));
    }

    @Test
    void callWithNullMdcClearsForeignContextAndRestoresIt() {
        MDC.put(MdcContextManager.KEY_DATABASE_NAME, "foreign-db");

        String observed = MdcContextManager.callWithMdc(null,
                () -> MDC.get(MdcContextManager.KEY_DATABASE_NAME));

        assertNull(observed);
        assertEquals("foreign-db", MDC.get(MdcContextManager.KEY_DATABASE_NAME));
    }
}
