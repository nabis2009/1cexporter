package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.AbstractElasticsearchE2ETest;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end coverage for the disk-spill durability path against a real Elasticsearch backend.
 *
 * <p>Mirrors {@code SpillFsyncClickHouseE2ETest} but exercises the HTTP-based Bulk-API
 * backend instead of JDBC. The {@code SpillRecord} schema, fsync behavior, and
 * {@link SpillBufferFullException} contract must work identically regardless of
 * primary-storage implementation.
 *
 * @see SpillFsyncClickHouseE2ETest
 */
class SpillFsyncElasticsearchE2ETest extends AbstractElasticsearchE2ETest {

    private static final String DESTINATION = "elasticsearch";

    @TempDir
    Path tempDir;

    private Path spillDir;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        assertTrue(elasticsearchContainer.isRunning(), "Elasticsearch must be running before tests");
        spillDir = tempDir.resolve("spill");
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
    }

    @Test
    void shouldRetainSpillFilesAfterAbruptExporterTermination() throws Exception {
        var primary = new FailingPrimaryWriter("Elasticsearch unreachable");
        var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
        Supplier<CircuitBreaker.State> stateSupplier = () -> CircuitBreaker.State.OPEN;
        try (var replayService = new SpillReplayService(
                spillWriter, primary, stateSupplier, 60, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(
                     primary, spillWriter, replayService, metrics, DESTINATION)) {

            int batches = 7;
            for (int i = 0; i < batches; i++) {
                List<EventLogItem> batch = TestDataGenerator.generateBatch(10);
                // Failures are delivered via the returned future — force it with join().
                var batchFuture = fallback.writeEventLogDataAsync(batch);
                CompletionException ex = assertThrows(CompletionException.class, batchFuture::join);
                assertInstanceOf(SpilledToBufferException.class, ex.getCause());
            }
            assertEquals(batches, spillWriter.getPendingFileCount());
        }

        // Reopen on the same directory — fsync ensures the new reader sees full content.
        try (var fresh = new DiskSpillWriter(spillDir, 100, DESTINATION, null)) {
            List<Path> files = fresh.listSpillFiles();
            assertEquals(7, files.size(), "All spill files must be visible after abrupt termination");
            for (Path file : files) {
                long size = Files.size(file);
                assertTrue(size > 0, "Spill file " + file.getFileName() + " is empty — fsync failed");
                List<EventLogItem> items = fresh.read(file);
                assertEquals(10, items.size(),
                        "Spill file " + file.getFileName() + " must contain 10 items");
            }
        }
    }

    @Test
    void shouldThrowSpillBufferFullException_whenSizeLimitExceeded() throws Exception {
        var primary = new FailingPrimaryWriter("ES down");
        var spillWriter = new DiskSpillWriter(spillDir, 1, DESTINATION, metrics);
        Supplier<CircuitBreaker.State> stateSupplier = () -> CircuitBreaker.State.OPEN;
        try (var replayService = new SpillReplayService(
                spillWriter, primary, stateSupplier, 60, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(
                     primary, spillWriter, replayService, metrics, DESTINATION)) {

            List<EventLogItem> filler = TestDataGenerator.generateBatch(200);
            // Fill the buffer until it overflows. Failures arrive via the returned future,
            // so force them with join() (wraps the cause in CompletionException).
            boolean overflowed = false;
            for (int i = 0; i < 200 && !overflowed; i++) {
                var fillerFuture = fallback.writeEventLogDataAsync(filler);
                CompletionException thrown = assertThrows(CompletionException.class, fillerFuture::join);
                Throwable cause = thrown.getCause();
                if (cause instanceof SpilledToBufferException) {
                    continue; // buffer still has room — this batch was spilled
                }
                // Overflow: FallbackEventLogWriter consumes the SpillBufferFullException
                // and surfaces a terminal (non-retryable) failure; the drop itself is
                // recorded in the onec.log.events.spill.dropped metric (asserted below).
                assertInstanceOf(RetryExhaustedException.class, cause,
                        "Buffer-full must surface as a terminal failure, got: " + cause);
                overflowed = true;
            }
            assertTrue(overflowed, "Buffer must overflow within 200 iterations");
        }

        var droppedCounter = registry.find("onec.log.events.spill.dropped")
                .tag("destination", DESTINATION).counter();
        assertNotNull(droppedCounter, "Drop metric must be registered");
        assertTrue(droppedCounter.count() > 0,
                "Drop metric must be incremented when buffer overflows");
    }

    @Test
    void shouldReplaySpilledItemsToElasticsearchAfterRecovery() throws Exception {
        String testIndex = "spill-fsync-it-" + UUID.randomUUID().toString().substring(0, 8);

        // Phase 1: ES present but FailingPrimaryWriter forces spill.
        var primaryFail = new FailingPrimaryWriter("Elasticsearch unreachable");
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(
                     spillWriter, primaryFail, () -> CircuitBreaker.State.OPEN,
                     60, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(
                     primaryFail, spillWriter, replayService, metrics, DESTINATION)) {

            for (int i = 0; i < 3; i++) {
                List<EventLogItem> batch = TestDataGenerator.generateBatch(10);
                // Failures are delivered via the returned future — force it with join().
                var batchFuture = fallback.writeEventLogDataAsync(batch);
                CompletionException ex = assertThrows(CompletionException.class, batchFuture::join);
                assertInstanceOf(SpilledToBufferException.class, ex.getCause());
            }
            assertEquals(3, spillWriter.getPendingFileCount());
        }

        // Phase 2: replay through real ES.
        ElasticSearchStorageSettings settings = createSettings(testIndex);
        try (ElasticSearchStorage realEs = new ElasticSearchStorage(settings, NOPLogger.NOP_LOGGER);
             var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(
                     spillWriter, realEs, () -> CircuitBreaker.State.CLOSED,
                     60, DESTINATION, metrics)) {

            assertEquals(3, spillWriter.getPendingFileCount(),
                    "Spill files must survive into the second exporter run");

            replayService.replayPending();

            await().atMost(15, SECONDS)
                    .pollInterval(200, MILLISECONDS)
                    .untilAsserted(() -> assertEquals(0, spillWriter.getPendingFileCount(),
                            "All spill files must be replayed and deleted"));
        }
    }

    private ElasticSearchStorageSettings createSettings(String index) {
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.getNodes().add(new ElasticSearchNode(
                getElasticsearchUrl(),
                AuthenticationType.BASIC,
                null, null,
                ELASTICSEARCH_TEST_USERNAME,
                ELASTICSEARCH_TEST_PASSWORD,
                false));
        settings.setIndex(index);
        settings.setSeparation("M");
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        return settings;
    }

    private static final class FailingPrimaryWriter implements EventLogWriter {
        private final String reason;

        FailingPrimaryWriter(String reason) {
            this.reason = reason;
        }

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            return CompletableFuture.failedFuture(new RetryExhaustedException(reason));
        }

        @Override
        public void close() {
            // no-op
        }
    }
}
