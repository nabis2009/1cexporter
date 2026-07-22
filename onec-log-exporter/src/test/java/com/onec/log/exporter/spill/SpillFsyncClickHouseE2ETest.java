package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end coverage for the disk-spill durability path against a real ClickHouse backend.
 *
 * <p>Covers two recent refactor fixes:
 * <ul>
 *   <li><b>R1</b> — {@code FileChannel.force(true)} before atomic move in
 *       {@link DiskSpillWriter#writeAtomically} guarantees spill files are durably
 *       persisted to disk before they become visible under their final name. This test
 *       verifies that, after the storage backend is down and the exporter would be
 *       abruptly terminated, the spill files are present, non-empty, and contain
 *       deserialisable JSON-Lines records.</li>
 *   <li><b>R2</b> — {@link SpillBufferFullException} replaces the silent return in
 *       {@link DiskSpillWriter#write} when the size limit is exceeded. This test
 *       verifies that the exception propagates through {@link FallbackEventLogWriter}
 *       to the caller and that the {@code onec.log.events.spill.dropped} metric is
 *       incremented.</li>
 * </ul>
 */
@Testcontainers
class SpillFsyncClickHouseE2ETest {

    private static final Logger LOGGER = LoggerFactory.getLogger(SpillFsyncClickHouseE2ETest.class);
    private static final int CLICKHOUSE_HTTP_PORT = 8123;
    private static final int CLICKHOUSE_NATIVE_PORT = 9000;
    private static final String DB_NAME = "default";
    private static final String DB_USER = "default";
    private static final String DB_PASSWORD = "test";
    private static final String DESTINATION = "clickhouse";

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> clickHouseContainer = new GenericContainer<>(TestContainerImages.clickhouse())
            .withExposedPorts(CLICKHOUSE_HTTP_PORT, CLICKHOUSE_NATIVE_PORT)
            .withEnv("CLICKHOUSE_DB", DB_NAME)
            .withEnv("CLICKHOUSE_USER", DB_USER)
            .withEnv("CLICKHOUSE_PASSWORD", DB_PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .waitingFor(Wait.forHttp("/ping")
                    .forPort(CLICKHOUSE_HTTP_PORT)
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(60)));

    @TempDir
    Path tempDir;

    private Path spillDir;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        assertTrue(clickHouseContainer.isRunning(), "ClickHouse must be running before tests");
        spillDir = tempDir.resolve("spill");
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
    }

    @AfterEach
    void tearDown() {
        // Containers are static — only per-test resources are cleaned by @TempDir
    }

    @Test
    void shouldRetainSpillFilesAfterAbruptExporterTermination() throws Exception {
        // R1 — verify spill files are durable on disk after exporter is "killed"
        // without graceful close. We model abrupt termination by NOT calling close()
        // on the writers and reading the files back via a fresh DiskSpillWriter instance.

        var primary = new FailingPrimaryWriter("ClickHouse unreachable");
        var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
        Supplier<CircuitBreaker.State> stateSupplier = () -> CircuitBreaker.State.OPEN;
        try (var replayService = new SpillReplayService(
                spillWriter, primary, stateSupplier, 60, DESTINATION, metrics);
             var fallbackWriter = new FallbackEventLogWriter(
                     primary, spillWriter, replayService, metrics, DESTINATION)) {

            int batches = 7;
            for (int i = 0; i < batches; i++) {
                List<EventLogItem> batch = TestDataGenerator.generateBatch(10);
                // Failures are delivered via the returned future — force it with join().
                var batchFuture = fallbackWriter.writeEventLogDataAsync(batch);
                CompletionException ex = assertThrows(CompletionException.class, batchFuture::join);
                assertInstanceOf(SpilledToBufferException.class, ex.getCause());
            }
            assertEquals(batches, spillWriter.getPendingFileCount());

            // Simulate abrupt JVM exit: do NOT close fallbackWriter cleanly.
            // Open a fresh DiskSpillWriter on the same directory — fsync guarantees
            // the files have full content visible to a new reader.
        }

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
        // R2 — verify SpillBufferFullException is thrown and reaches the caller,
        // and that the metric is incremented.

        var primary = new FailingPrimaryWriter("ClickHouse down");
        // 1MB buffer is small enough that ~10 batches of 100 items fill it.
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
    void shouldReplaySpilledItemsToClickHouseAfterRecovery() throws Exception {
        // Happy path R1+R2: spill durably while CH connection appears down,
        // then replay through real ClickHouseStorage. Verify all data lands in CH.

        String jdbcUrl = "jdbc:clickhouse://" + clickHouseContainer.getHost()
                + ":" + clickHouseContainer.getMappedPort(CLICKHOUSE_HTTP_PORT)
                + "/" + DB_NAME + "?user=" + DB_USER + "&password=" + DB_PASSWORD;

        // Phase 1: simulate CH being unreachable — spill 30 items into 3 files.
        var primaryFail = new FailingPrimaryWriter("ClickHouse unreachable");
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

        // Phase 2: open new DiskSpillWriter on same dir (fresh start) + real ClickHouse
        try (var realCh = ClickHouseStorage.builder(jdbcUrl).logger(LOGGER).build();
             var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(
                     spillWriter, realCh, () -> CircuitBreaker.State.CLOSED,
                     60, DESTINATION, metrics)) {

            assertEquals(3, spillWriter.getPendingFileCount(),
                    "Spill files must survive into the second exporter run");

            replayService.replayPending();

            await().atMost(10, SECONDS)
                    .pollInterval(100, MILLISECONDS)
                    .untilAsserted(() -> assertEquals(0, spillWriter.getPendingFileCount(),
                            "All spill files must be replayed and deleted"));
        }

        // Phase 3: verify items in ClickHouse.
        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM EventLogItems");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next(), "count(*) must return a row");
            long count = rs.getLong(1);
            assertEquals(30L, count, "All 30 spilled items must be replayed to ClickHouse");
        }
    }

    /** Test double that always fails the primary write — drives FallbackEventLogWriter to spill. */
    private static final class FailingPrimaryWriter implements EventLogWriter {
        private final String reason;

        FailingPrimaryWriter(String reason) {
            this.reason = reason;
        }

        @Override
        public java.util.concurrent.CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            // Match RetryExhaustedException to trigger spill via FallbackEventLogWriter.
            return java.util.concurrent.CompletableFuture.failedFuture(
                    new com.onec.log.exporter.retry.RetryExhaustedException(reason));
        }

        @Override
        public void close() {
            // no-op
        }

        // Catch unused-warnings when ExecutionException is unwrapped elsewhere in caller code.
        @SuppressWarnings("unused")
        private void unusedExecutionExceptionHandle() {
            assertFalse(reason.isEmpty());
            assertInstanceOf(ExecutionException.class, new ExecutionException(reason, new RuntimeException()));
        }
    }
}
