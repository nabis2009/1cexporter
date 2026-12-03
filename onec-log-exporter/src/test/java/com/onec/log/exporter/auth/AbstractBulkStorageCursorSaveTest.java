package com.onec.log.exporter.auth;

import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * How {@link AbstractBulkStorage#completeCursorSave} reports a cursor write the backend refused
 * (GitLab #50) and one it could not apply at all (GitLab #75).
 *
 * <p>One refusal is the expected outcome for a straggler abandoned by
 * {@code CursorWatermarkPersister} and stays at DEBUG. A run of them with no accepted write in
 * between means the stored document is ahead of the ids this exporter produces — the cursor is not
 * advancing at all — and has to be visible without DEBUG logging enabled. Anything that is not a
 * refusal is a failure and must reach the persister as one.
 */
class AbstractBulkStorageCursorSaveTest {

    private static final EventLogPosition POSITION = new EventLogPosition("00000009.lgp", 3000, 3000, 30);

    @Test
    void aSingleRefusalStaysAtDebugAndCompletesNormally() throws Exception {
        Logger logger = mock(Logger.class);
        try (FakeBulkStorage storage = new FakeBulkStorage(logger)) {
            storage.failSavesWith(AbstractBulkStorage.HTTP_CONFLICT);

            assertDoesNotThrow(() ->
                    storage.saveEventLogPositionAsync(POSITION).get(5, TimeUnit.SECONDS));

            verify(logger).debug(anyString(), any(), any());
            verify(logger, never()).warn(anyString(), any(), any(), any());
        }
    }

    @Test
    void aRunOfRefusalsEscalatesToWarn() throws Exception {
        Logger logger = mock(Logger.class);
        try (FakeBulkStorage storage = new FakeBulkStorage(logger)) {
            storage.failSavesWith(AbstractBulkStorage.HTTP_CONFLICT);

            for (int id = 1; id <= AbstractBulkStorage.CURSOR_CONFLICT_WARN_EVERY; id++) {
                storage.saveEventLogPositionAsync(new EventLogPosition("00000009.lgp", 3000, 3000, id))
                        .get(5, TimeUnit.SECONDS);
            }

            verify(logger, times(1)).warn(anyString(), any(), any(), any());
            verify(logger, times(AbstractBulkStorage.CURSOR_CONFLICT_WARN_EVERY - 1))
                    .debug(anyString(), any(), any());
        }
    }

    @Test
    void anAcceptedWriteResetsTheRun() throws Exception {
        Logger logger = mock(Logger.class);
        try (FakeBulkStorage storage = new FakeBulkStorage(logger)) {
            storage.failSavesWith(AbstractBulkStorage.HTTP_CONFLICT);
            for (int id = 1; id < AbstractBulkStorage.CURSOR_CONFLICT_WARN_EVERY; id++) {
                storage.saveEventLogPositionAsync(new EventLogPosition("00000009.lgp", 3000, 3000, id))
                        .get(5, TimeUnit.SECONDS);
            }
            storage.acceptSaves();
            storage.saveEventLogPositionAsync(POSITION).get(5, TimeUnit.SECONDS);

            // The counter restarts from the accepted write, so the refusals before it never add up
            // to a WARN — the escalation is about a cursor that is standing still, not a total.
            storage.failSavesWith(AbstractBulkStorage.HTTP_CONFLICT);
            storage.saveEventLogPositionAsync(POSITION).get(5, TimeUnit.SECONDS);
            verify(logger, never()).warn(anyString(), any(), any(), any());
        }
    }

    /**
     * GitLab #75. A 503, an unreachable node, a cursor index blocked for writes by the flood-stage
     * watermark — none of them is a straggler the cluster deliberately refused, and reporting them as
     * success leaves {@code CursorWatermarkPersister} with nothing to count, hold or retry.
     */
    @Test
    void aFailureThatIsNotARefusalFailsTheFuture() throws Exception {
        Logger logger = mock(Logger.class);
        try (FakeBulkStorage storage = new FakeBulkStorage(logger)) {
            storage.failSavesWith(503);

            ExecutionException thrown = assertThrows(ExecutionException.class, () ->
                    storage.saveEventLogPositionAsync(POSITION).get(5, TimeUnit.SECONDS));

            assertTrue(thrown.getCause().getMessage().contains("Failed to save event log position"),
                    "Cause should name the failed cursor save, got: " + thrown.getCause().getMessage());
            assertTrue(thrown.getCause().getCause() instanceof FakeBulkStorage.StatusException,
                    "The backend failure must stay in the chain for the persister to log");
        }
    }

    /**
     * A failure the backend did not classify at all (a transport error, a JSON parse failure in front
     * of the cluster) is not a refusal either — {@code httpStatusOf} reports no status, and the
     * conservative reading of no status is "failed".
     */
    @Test
    void anUnclassifiedFailureFailsTheFuture() throws Exception {
        Logger logger = mock(Logger.class);
        try (FakeBulkStorage storage = new FakeBulkStorage(logger)) {
            storage.failSavesWith(AbstractBulkStorage.NO_HTTP_STATUS);

            assertThrows(ExecutionException.class, () ->
                    storage.saveEventLogPositionAsync(POSITION).get(5, TimeUnit.SECONDS));
        }
    }
}
