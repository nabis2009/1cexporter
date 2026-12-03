package com.onec.log.exporter.auth;

import com.onec.log.exporter.cursor.CursorWatermarkPersister;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogPosition;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.helpers.NOPLogger;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * GitLab #75, end to end over the two collaborators that make the metric and the retry real:
 * {@link AbstractBulkStorage} classifies the cursor write, {@link CursorWatermarkPersister} counts,
 * holds and retries it.
 *
 * <p>Before the fix every non-409 outcome completed the future normally, so {@code persist} returned
 * {@code true} on a cursor that was never written: {@code onec.log.cursor.failures} could not move
 * for Elasticsearch or OpenSearch, the watermark left {@code pending}, and the run went on with a
 * durable cursor stuck at the last accepted write.
 */
@Timeout(20)
class BulkStorageCursorFailureReachesPersisterTest {

    private static final String DESTINATION = "test";
    private static final Duration SAVE_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration RETRY_DELAY = Duration.ofMillis(50);
    private static final Duration WARN_INTERVAL = Duration.ofSeconds(30);

    private static EventLogPosition position(long id) {
        return new EventLogPosition("00000009.lgp", id * 100, id * 10, id);
    }

    private static double cursorFailures(SimpleMeterRegistry registry) {
        Counter counter = registry.find("onec.log.cursor.failures").tag("destination", DESTINATION).counter();
        return counter == null ? 0.0 : counter.count();
    }

    @Test
    void anUnavailableCursorStorageIsCountedHeldAndRetried() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (FakeBulkStorage storage = new FakeBulkStorage(NOPLogger.NOP_LOGGER);
             CursorWatermarkPersister persister = new CursorWatermarkPersister(
                     storage, DESTINATION, SAVE_TIMEOUT, RETRY_DELAY, WARN_INTERVAL,
                     NOPLogger.NOP_LOGGER, new ExportMetrics(registry))) {

            storage.failSavesWith(503);
            persister.offer(position(7));

            // Counted per failed attempt, and retried while the storage stays down.
            await().atMost(10, TimeUnit.SECONDS).until(() -> cursorFailures(registry) >= 2);
            assertThat(storage.storedPosition()).isNull();
            assertThat(persister.lastPersistedId()).isEqualTo(Long.MIN_VALUE);

            // The held watermark is the one that lands once the storage comes back.
            storage.acceptSaves();
            await().atMost(10, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 7);
            assertThat(storage.storedPosition().getId()).isEqualTo(7);
        }
    }

    /**
     * The mirror case, and the one the fix must not break: a stale write the cluster deliberately
     * refuses is not a failure — the durable cursor is already at or past that position.
     */
    @Test
    void aRefusedStaleWriteIsNotCountedAsAFailure() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (FakeBulkStorage storage = new FakeBulkStorage(NOPLogger.NOP_LOGGER);
             CursorWatermarkPersister persister = new CursorWatermarkPersister(
                     storage, DESTINATION, SAVE_TIMEOUT, RETRY_DELAY, WARN_INTERVAL,
                     NOPLogger.NOP_LOGGER, new ExportMetrics(registry))) {

            storage.failSavesWith(AbstractBulkStorage.HTTP_CONFLICT);
            persister.offer(position(7));

            await().atMost(10, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 7);
            assertThat(cursorFailures(registry)).isZero();
            assertThat(storage.saveAttempts()).isEqualTo(1);
        }
    }
}
