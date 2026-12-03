package com.onec.log.exporter.auth;

import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test pinning the partial-bulk-failure recovery contract of {@link AbstractBulkStorage}
 * (prerequisite for the 8.8.1 AbstractRetryingStorage refactor — task D3.8).
 *
 * <p>Two invariants the bulk retry path MUST preserve (they differ fundamentally from whole-batch HTTP
 * retry and are relied on by the RPO-safe spill layer):
 * <ol>
 *   <li>on a partial bulk failure, ONLY the failed items are re-sent (item-level recovery, not the whole
 *       batch) — verified by capturing each {@code executeBulk} batch;</li>
 *   <li>when items keep failing past {@code maximumRetries}, the write <b>fails</b> (surfaces for spill),
 *       it is never silently dropped.</li>
 * </ol>
 */
class AbstractBulkStoragePartialFailureTest {

    @Test
    void onlyFailedItemsAreRetriedAfterPartialFailure() throws Exception {
        // First bulk: items 0 and 2 succeed, items 1 and 3 fail. Second bulk: both retried items succeed.
        var responses = new ArrayList<AbstractBulkStorage.BulkResult>();
        responses.add(new AbstractBulkStorage.BulkResult(true, List.of(
                ok("0"), error("1"), ok("2"), error("3"))));
        responses.add(new AbstractBulkStorage.BulkResult(false, List.of(ok("0"), ok("1"))));

        var idx = new AtomicInteger(0);
        try (FakeBulkStorage storage = new FakeBulkStorage(2, batch -> responses.get(idx.getAndIncrement()))) {
            List<EventLogItem> batch = sameDateTimeBatch(4); // ids 1..4, one IndexBatch
            storage.writeEventLogDataAsync(batch).get();

            assertEquals(2, storage.capturedBatches.size(), "exactly one initial + one retry bulk call");
            assertEquals(4, storage.capturedBatches.get(0).size(), "first bulk sends the whole batch");

            // The retry must carry ONLY the two failed items (indices 1 and 3 → ids 2 and 4), not the whole batch.
            List<Long> retriedIds = storage.capturedBatches.get(1).stream().map(EventLogItem::getId).toList();
            assertEquals(List.of(batch.get(1).getId(), batch.get(3).getId()), retriedIds);
        }
    }

    @Test
    void persistentPartialFailureSurfacesInsteadOfSilentDrop() {
        // Every bulk leaves the first item failing → never fully succeeds.
        Function<IndexBatch, AbstractBulkStorage.BulkResult> alwaysPartial = b -> {
            List<AbstractBulkStorage.BulkItemResult> items = new ArrayList<>();
            for (int i = 0; i < b.entities().size(); i++) {
                items.add(i == 0 ? error(String.valueOf(i)) : ok(String.valueOf(i)));
            }
            return new AbstractBulkStorage.BulkResult(true, items);
        };
        try (FakeBulkStorage storage = new FakeBulkStorage(2, alwaysPartial)) { // maximumRetries=2
            List<EventLogItem> batch = sameDateTimeBatch(3);
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(batch).get());

            assertTrue(ex.getCause() instanceof RuntimeException, "failure must surface for spill/replay");
            // initial attempt + maximumRetries retries = 3 bulk calls.
            assertEquals(3, storage.capturedBatches.size());
        }
    }

    /**
     * A bulk call that fails outright, with no response to narrow the batch down, is retried
     * {@code maximumRetries} times and then surfaces with its own failure. Here the reconnect before
     * each retry hands back another fake client, so every attempt reaches the responder and is counted.
     * From the eleventh call on the backend accepts: a write whose retries are not bounded ends in
     * success instead of hanging the test.
     */
    @Test
    void failedBulkCallIsRetriedUpToMaximumRetriesThenSurfaces() {
        var calls = new AtomicInteger();
        var transportFailure = new IllegalStateException("connection reset");
        try (FakeBulkStorage storage = new FakeBulkStorage(2, _ -> {
            if (calls.incrementAndGet() <= 10) {
                throw transportFailure;
            }
            return new AbstractBulkStorage.BulkResult(false, List.of());
        })) {
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(sameDateTimeBatch(2)).get());

            assertEquals(3, storage.capturedBatches.size(), "initial attempt + maximumRetries retries");
            assertSame(transportFailure, ex.getCause().getCause(), "the last attempt's failure surfaces");
        }
    }


    // === "errors: true" must never be reported as success (issue #32) ===

    @Test
    void hasErrorsWithEmptyItemsRetriesOnceThenFails() {
        // errors=true with no per-item detail at all: the response cannot say what was persisted.
        try (FakeBulkStorage storage = new FakeBulkStorage(2,
                _ -> new AbstractBulkStorage.BulkResult(true, List.of()))) {
            List<EventLogItem> batch = sameDateTimeBatch(3);

            assertThrows(ExecutionException.class, () -> storage.writeEventLogDataAsync(batch).get(),
                    "an unusable response must fail so the batch reaches spill/replay");

            // unattributed == n → exactly one retry, NOT maximumRetries: retrying a full batch blindly
            // only multiplies duplicates, the failing set cannot narrow.
            assertEquals(2, storage.capturedBatches.size());
            assertEquals(3, storage.capturedBatches.get(1).size(), "the whole batch is retried once");
        }
    }

    @Test
    void hasErrorsWithNullItemsFailsWithoutNpe() {
        try (FakeBulkStorage storage = new FakeBulkStorage(2,
                _ -> new AbstractBulkStorage.BulkResult(true, null))) {
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(sameDateTimeBatch(2)).get());

            // The compact constructor normalises null → List.of(), so this is an ordinary failure and
            // not an NPE escaping the handle() continuation (an NPE would be spilled as a hopeless batch).
            assertFalse(ex.getCause() instanceof NullPointerException,
                    "null items must not surface as an NPE: the spill would hold it as a hopeless batch");
        }
    }

    @Test
    void truncatedItemsRetryTheUntestedTailToo() throws Exception {
        // 4 entities, but the response only accounts for the first two — and one of them failed.
        var responses = new ArrayList<AbstractBulkStorage.BulkResult>();
        responses.add(new AbstractBulkStorage.BulkResult(true, List.of(ok("0"), error("1"))));
        responses.add(new AbstractBulkStorage.BulkResult(false, List.of(ok("0"), ok("1"), ok("2"))));

        var idx = new AtomicInteger(0);
        try (FakeBulkStorage storage = new FakeBulkStorage(2, _ -> responses.get(idx.getAndIncrement()))) {
            List<EventLogItem> batch = sameDateTimeBatch(4);
            storage.writeEventLogDataAsync(batch).get();

            // The retry carries the attributed failure (index 1) AND the never-confirmed tail (2, 3).
            // Previously the tail was dropped from retryData entirely and silently lost.
            List<Long> retriedIds = storage.capturedBatches.get(1).stream().map(EventLogItem::getId).toList();
            assertEquals(List.of(batch.get(1).getId(), batch.get(2).getId(), batch.get(3).getId()),
                    retriedIds);
        }
    }

    @Test
    void hasErrorsButEveryItemReportsSuccessFails() {
        try (FakeBulkStorage storage = new FakeBulkStorage(2,
                b -> new AbstractBulkStorage.BulkResult(true,
                        b.entities().stream().map(_ -> ok("x")).toList()))) {
            assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(sameDateTimeBatch(3)).get(),
                    "a self-contradicting response must not advance the cursor");
            assertEquals(2, storage.capturedBatches.size(), "blind response → one retry only");
        }
    }

    @Test
    void moreResultsThanEntitiesFailsWholeBatch() {
        try (FakeBulkStorage storage = new FakeBulkStorage(2,
                _ -> new AbstractBulkStorage.BulkResult(true, List.of(ok("0"), ok("1"), ok("2"))))) {
            assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(sameDateTimeBatch(2)).get(),
                    "positional mapping is meaningless when the response is longer than the request");
            assertEquals(2, storage.capturedBatches.size());
        }
    }

    @Test
    void attributedThenBlindResponseFailsImmediately() {
        // attempt 0 attributes a failure (full retry budget), attempt 1 comes back blind.
        var responses = new ArrayList<AbstractBulkStorage.BulkResult>();
        responses.add(new AbstractBulkStorage.BulkResult(true, List.of(ok("0"), error("1"), ok("2"))));
        responses.add(new AbstractBulkStorage.BulkResult(true, List.of()));

        var idx = new AtomicInteger(0);
        try (FakeBulkStorage storage = new FakeBulkStorage(2, _ -> responses.get(idx.getAndIncrement()))) {
            assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(sameDateTimeBatch(3)).get());

            // Once trust in the response is gone there is nothing left to narrow down, so attempt >= 1
            // ends it rather than spending the remaining budget blindly.
            assertEquals(2, storage.capturedBatches.size());
        }
    }

    @Test
    void unattributedEventsAreCountedOnceOnTheFirstResponseOnly() {
        var registry = new SimpleMeterRegistry();
        var metrics = new ExportMetrics(registry);

        try (FakeBulkStorage storage = new FakeBulkStorage(2,
                _ -> new AbstractBulkStorage.BulkResult(true, List.of()), metrics)) {
            assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(sameDateTimeBatch(3)).get());
        }

        // Tag must be the resolver-derived name so the series joins with events.lost. FakeBulkStorage →
        // "fakebulkstorage" minus "storage" → "fakebulk". NOT getStorageDisplayName() ("Fake").
        Counter counter = registry.find("onec.log.events.bulk.unattributed")
                .tag("destination", "fakebulk").counter();
        assertNotNull(counter, "counter must be tagged with the resolver-derived destination");
        // Two bulk calls happened, but the batch of 3 is counted once: the handler runs per attempt and
        // counting on every attempt would double-count against events.exported.
        assertEquals(3.0, counter.count());

        // events.lost stays untouched — the storage does not own that decision.
        Counter lost = registry.find("onec.log.events.lost").counter();
        assertTrue(lost == null || lost.count() == 0.0);
    }

    /** Builds {@code n} items (ids 1..n) sharing one dateTime so they group into a single IndexBatch. */
    private static List<EventLogItem> sameDateTimeBatch(int n) {
        LocalDateTime when = LocalDateTime.of(2024, 1, 1, 0, 0);
        List<EventLogItem> items = new ArrayList<>(n);
        for (int i = 1; i <= n; i++) {
            items.add(TestDataGenerator.builder()
                    .id(i).fileName("00000001.lgp").endPosition(i).lgfEndPosition(i).dateTime(when).build());
        }
        return items;
    }

    private static AbstractBulkStorage.BulkItemResult ok(String id) {
        return new AbstractBulkStorage.BulkItemResult(id, false, null);
    }

    private static AbstractBulkStorage.BulkItemResult error(String id) {
        return new AbstractBulkStorage.BulkItemResult(id, true, "mapping error");
    }

    /**
     * Minimal in-memory bulk storage: drives {@link AbstractBulkStorage} via a pre-connected client.
     * A responder that throws stands for a bulk call failing in transport.
     */
    private static final class FakeBulkStorage extends AbstractBulkStorage<OpenSearchNode, Object> {
        final List<List<EventLogItem>> capturedBatches = new ArrayList<>();
        private final transient Function<IndexBatch, BulkResult> responder;

        FakeBulkStorage(int maximumRetries, Function<IndexBatch, BulkResult> responder) {
            this(maximumRetries, responder, null);
        }

        FakeBulkStorage(int maximumRetries, Function<IndexBatch, BulkResult> responder,
                        ExportMetrics metrics) {
            super(settings(maximumRetries), List.of(new OpenSearchNode(
                            "http://localhost:9200", AuthenticationType.NONE, null, null, null, null)),
                    FakeBulkStorage.class, NOPLogger.NOP_LOGGER, metrics, new Object());
            this.responder = responder;
        }

        private static AbstractStorageSettings settings(int maximumRetries) {
            AbstractStorageSettings s = new AbstractStorageSettings() {};
            s.setMaximumRetries(maximumRetries);
            s.setRetryBaseDelayMs(1);
            s.setMaxRetryTimeout(Duration.ofMillis(10));
            return s;
        }

        @Override
        protected CompletableFuture<BulkResult> executeBulk(Object connected, IndexBatch batch) {
            capturedBatches.add(new ArrayList<>(batch.entities()));
            try {
                return CompletableFuture.completedFuture(responder.apply(batch));
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        @Override protected String getStorageType() { return "fake"; }
        @Override protected String getStorageDisplayName() { return "Fake"; }
        @Override protected RuntimeException createStorageException(String message) { return new RuntimeException(message); }
        @Override protected RuntimeException createStorageException(String message, Throwable cause) { return new RuntimeException(message, cause); }
        @Override protected Object connectToNodes(List<OpenSearchNode> nodes, Duration maxRetryTimeout, AtomicInteger nodeIndex, String indexName) { return new Object(); }
        @Override protected void closeConnectedClient(Object client) { /* no-op */ }
        @Override protected void onClientConnected() { /* no-op */ }
        @Override protected CompletableFuture<EventLogPosition> doReadPosition(Object connected, String cursorIdx, String cursorId) { return CompletableFuture.completedFuture(null); }
        @Override protected CompletableFuture<Void> doSavePosition(Object connected, String cursorIdx, String cursorId, CursorDoc doc) { return CompletableFuture.completedFuture(null); }
        @Override protected String fixIndexName(String name) { return name; }
        @Override protected String getSettingsIndex(AbstractStorageSettings settings) { return "test-index"; }
        @Override protected String getSettingsCursorIndex(AbstractStorageSettings settings) { return null; }
        @Override protected String getSettingsSeparation(AbstractStorageSettings settings) { return ""; }
        @Override protected boolean getSettingsDeterministicIds(AbstractStorageSettings settings) { return false; }
    }
}
