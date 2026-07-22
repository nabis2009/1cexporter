package com.onec.log.exporter.auth;

import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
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

    /** Minimal in-memory bulk storage: drives {@link AbstractBulkStorage} via a pre-connected client. */
    private static final class FakeBulkStorage extends AbstractBulkStorage<OpenSearchNode, Object> {
        final List<List<EventLogItem>> capturedBatches = new ArrayList<>();
        private final transient Function<IndexBatch, BulkResult> responder;

        FakeBulkStorage(int maximumRetries, Function<IndexBatch, BulkResult> responder) {
            super(settings(maximumRetries), List.of(new OpenSearchNode(
                            "http://localhost:9200", AuthenticationType.NONE, null, null, null, null)),
                    FakeBulkStorage.class, NOPLogger.NOP_LOGGER, null, new Object());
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
            return CompletableFuture.completedFuture(responder.apply(batch));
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
