package com.onec.log.exporter.elasticsearch;

import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.cursor.CursorWatermarkPersister;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.AbstractElasticsearchE2ETest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab #50: the Elasticsearch cursor must not roll backwards when an older save lands after a
 * newer one.
 *
 * <p>{@code CursorWatermarkPersister.persist} bounds each attempt with {@code saveTimeout} and, once
 * it elapses, abandons the attempt without cancelling it — the request stays in flight inside the
 * backend — and issues the next watermark. So a slow {@code save(30)} can be applied by the cluster
 * <em>after</em> {@code save(40)} has already been applied. Every other backend has a second line of
 * defence against that (a monotonic guard in {@code LogstashCursorStorage}, {@code ORDER BY Id DESC}
 * on read in ClickHouse); ES/OS had none, and a plain index-by-fixed-id is last-write-wins.
 *
 * <p>The tests reproduce the observable end state of that interleaving deterministically: the older
 * write is issued after the newer one has completed, which is exactly what the straggler does.
 */
class CursorMonotonicityElasticsearchE2ETest extends AbstractElasticsearchE2ETest {

    private static final int TIMEOUT_SECONDS = 30;
    /** How long the abandoned save stays in flight — comfortably past the persister's saveTimeout. */
    private static final Duration STRAGGLER_DELAY = Duration.ofSeconds(2);

    private String index;
    private String cursorIndex;
    private ElasticSearchStorage storage;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        index = "cur-items-" + suffix;
        cursorIndex = "cur-cursor-" + suffix;
        storage = new ElasticSearchStorage(settings(), NOPLogger.NOP_LOGGER);
    }

    @AfterEach
    void tearDown() {
        if (storage != null) {
            storage.close();
        }
    }

    @Test
    void staleCursorSaveDoesNotRollBackDurablePosition() throws Exception {
        save("00000010.lgp", 4000, 40);

        // The straggler abandoned by saveTimeout finally reaches the cluster.
        save("00000009.lgp", 3000, 30);

        EventLogPosition durable = read();
        assertNotNull(durable, "cursor must exist after the first save");
        assertEquals(40, durable.getId(), "an older watermark must not overwrite a newer one");
        assertEquals("00000010.lgp", durable.getFileName());
        assertEquals(4000, durable.getEndPosition());
    }

    @Test
    void newerCursorSaveStillAdvancesPosition() throws Exception {
        save("00000010.lgp", 4000, 40);
        save("00000011.lgp", 5000, 41);

        EventLogPosition durable = read();
        assertNotNull(durable);
        assertEquals(41, durable.getId(), "the guard must not block a genuinely newer watermark");
        assertEquals("00000011.lgp", durable.getFileName());
        assertEquals(5000, durable.getEndPosition());
    }

    @Test
    void repeatedSaveOfTheSameWatermarkIsNotAFailure() throws Exception {
        save("00000010.lgp", 4000, 40);
        // A retry of the same watermark must complete normally, not fail the persister's future.
        save("00000010.lgp", 4000, 40);

        EventLogPosition durable = read();
        assertNotNull(durable);
        assertEquals(40, durable.getId());
    }

    /**
     * The mechanism itself, not just its end state: a real {@link CursorWatermarkPersister} with a short
     * {@code saveTimeout} abandons the slow {@code save(30)} — without cancelling it — persists
     * {@code save(40)}, and only then does the abandoned write reach the cluster. The OpenSearch twin has
     * no copy of this test: the persister is backend-agnostic, and the guard itself is covered there by
     * {@code staleCursorSaveDoesNotRollBackDurablePosition}.
     */
    @Test
    void abandonedSaveLandingAfterANewerOneDoesNotRollBackDurablePosition() throws Exception {
        EventLogPosition stale = new EventLogPosition("00000009.lgp", 3000, 3000, 30);
        EventLogPosition newer = new EventLogPosition("00000010.lgp", 4000, 4000, 40);
        var delayed = new DelayedSaveWriter(storage, stale.getId(), STRAGGLER_DELAY);

        try (CursorWatermarkPersister persister = new CursorWatermarkPersister(
                delayed, "elasticsearch",
                Duration.ofMillis(200),   // saveTimeout: abandons the stale save long before it lands
                Duration.ofMillis(50),    // retryDelay
                Duration.ofSeconds(60),   // warnInterval
                NOPLogger.NOP_LOGGER)) {
            persister.offer(stale);
            // Offering both back to back would let the persister coalesce them and never issue the stale
            // save at all — the test would then pass with no guard in place. Wait until it is in flight.
            assertTrue(delayed.awaitIssued(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "the stale save must be in flight before the newer watermark is offered");
            persister.offer(newer);

            // The newer watermark is persisted while the stale one is still in flight.
            await(() -> {
                EventLogPosition current = read();
                return current != null && current.getId() == 40;
            }, "persister must reach id 40 while the abandoned save is still in flight");
        }

        // Now let the abandoned write land, and check it changed nothing.
        Thread.sleep(STRAGGLER_DELAY.plusSeconds(1).toMillis());
        EventLogPosition durable = read();
        assertNotNull(durable);
        assertEquals(40, durable.getId(), "the abandoned save must not roll the durable cursor back");
        assertEquals("00000010.lgp", durable.getFileName());
    }

    /** Delays the save of one position id, leaving it in flight while the persister moves on. */
    private static final class DelayedSaveWriter implements EventLogPositionWriter {
        private final EventLogPositionWriter delegate;
        private final long delayedId;
        private final Duration delay;
        private final CountDownLatch issued = new CountDownLatch(1);

        DelayedSaveWriter(EventLogPositionWriter delegate, long delayedId, Duration delay) {
            this.delegate = delegate;
            this.delayedId = delayedId;
            this.delay = delay;
        }

        @Override
        public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
            if (position.getId() != delayedId) {
                return delegate.saveEventLogPositionAsync(position);
            }
            issued.countDown();
            return CompletableFuture
                    .supplyAsync(() -> null, CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS))
                    .thenCompose(_ -> delegate.saveEventLogPositionAsync(position));
        }

        /** Completes once the persister has actually handed the delayed position over. */
        boolean awaitIssued(long timeout, TimeUnit unit) throws InterruptedException {
            return issued.await(timeout, unit);
        }
    }

    /** Condition that may throw, as reading the cursor back does. */
    private interface Check {
        boolean holds() throws Exception;
    }

    /**
     * Polls until the condition holds, treating a failed read as "not yet" rather than as a verdict.
     *
     * <p>The cursor index is created by the first save in this test, and a GET issued while its shard
     * is still {@code RECOVERING} comes back 503 — which the storage now surfaces instead of reporting
     * "no cursor" (GitLab #74). Inside a poll that is a transient to wait out; a failure that outlives
     * the deadline is not, so the last one is attached to the assertion.
     */
    private void await(Check condition, String message) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(TIMEOUT_SECONDS).toNanos();
        Exception lastFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                if (condition.holds()) {
                    return;
                }
                lastFailure = null;
            } catch (Exception e) {
                lastFailure = e;
            }
            Thread.sleep(50);
        }
        AssertionError error = new AssertionError(message);
        if (lastFailure != null) {
            error.initCause(lastFailure);
        }
        throw error;
    }

    private void save(String fileName, long endPosition, long id) throws Exception {
        storage.saveEventLogPositionAsync(new EventLogPosition(fileName, endPosition, endPosition, id))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private EventLogPosition read() throws Exception {
        return storage.readEventLogPositionAsync().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private ElasticSearchStorageSettings settings() {
        ElasticSearchStorageSettings s = new ElasticSearchStorageSettings();
        s.getNodes().add(new ElasticSearchNode(
                getElasticsearchUrl(),
                AuthenticationType.BASIC,
                null, null,
                ELASTICSEARCH_TEST_USERNAME,
                ELASTICSEARCH_TEST_PASSWORD,
                false));
        s.setIndex(index);
        s.setCursorIndex(cursorIndex);
        s.setSeparation("M");
        s.setMaximumRetries(2);
        s.setMaxRetryTimeout(Duration.ofSeconds(10));
        s.setStorageQualifier("cursor-monotonicity");
        return s;
    }
}
