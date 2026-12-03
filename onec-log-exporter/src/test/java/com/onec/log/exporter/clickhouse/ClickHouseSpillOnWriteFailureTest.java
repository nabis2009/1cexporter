package com.onec.log.exporter.clickhouse;

import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.exporter.spill.SpilledToBufferException;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * A ClickHouse write that fails for any reason lands in the spill buffer rather than being lost
 * (issue #109).
 *
 * <p>Runs the real {@link ClickHouseStorage}, {@link CircuitBreaker} (production defaults: 5 failures,
 * 30 s, 2 half-open calls), {@link DiskSpillWriter} and {@link FallbackEventLogWriter}; only the JDBC
 * edge and the replay are mocked. Before the fix a raw {@code SQLException} — the ordinary shape of an
 * unreachable ClickHouse — fell outside the decorator's closed list of spillable types, so every batch
 * until the breaker opened was counted lost and the cursor moved past it.
 *
 * <p>A write interrupted while it runs is the other way a batch could miss the buffer: the spill ran on
 * the interrupted executor thread and its file channel refused (issue #113).
 */
class ClickHouseSpillOnWriteFailureTest {

    private static final String DESTINATION = "clickhouse";
    private static final int BATCH_SIZE = 7;
    private static final int FAILURE_THRESHOLD = 5;
    private static final String POOL_TIMEOUT =
            "HikariPool-1 - Connection is not available, request timed out after 30000ms.";

    @TempDir
    Path spillDir;

    private ExecutorService executor;
    private ClickHouseClient client;
    private ClickHouseSchemaManager schemaManager;
    private SimpleMeterRegistry registry;
    private CircuitBreaker circuitBreaker;
    private ClickHouseStorage storage;
    private DiskSpillWriter spillWriter;
    private FallbackEventLogWriter fallback;

    @BeforeEach
    void setUp() {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        client = mock(ClickHouseClient.class);
        lenient().when(client.getDatabaseName()).thenReturn("testdb");
        schemaManager = mock(ClickHouseSchemaManager.class);

        registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        circuitBreaker = CircuitBreaker.builder("clickhouse-storage")
                .failureThreshold(FAILURE_THRESHOLD)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedCallsInHalfOpen(2)
                .build();
        storage = new ClickHouseStorage(new ClickHouseStorage.Dependencies(
                client, schemaManager, circuitBreaker,
                new ExponentialBackoffRetry(3, 10, NOPLogger.NOP_LOGGER),
                null, NOPLogger.NOP_LOGGER, executor));

        spillWriter = new DiskSpillWriter(spillDir, 64, DESTINATION, metrics);
        fallback = new FallbackEventLogWriter(storage, spillWriter, mock(SpillReplayService.class),
                metrics, DESTINATION);
    }

    @AfterEach
    void tearDown() throws Exception {
        storage.close();
        spillWriter.close();
        executor.close();
    }

    @Test
    @DisplayName("sentinel: a StorageException from the backend is spilled")
    void whenBackendThrowsStorageException_shouldSpill() throws Exception {
        when(client.getConnection())
                .thenThrow(new ClickHouseStorageException("simulated: backend unavailable"));

        Throwable outcome = writeAndGetFailure(TestDataGenerator.generateBatch(BATCH_SIZE));

        verify(client).getConnection();
        assertSpilledNotLost(outcome);
    }

    @Test
    @DisplayName("a pool timeout (SQLTransientConnectionException) is spilled, not lost")
    void whenPoolTimesOut_shouldSpill() throws Exception {
        when(client.getConnection())
                .thenThrow(new SQLTransientConnectionException(POOL_TIMEOUT, "08001"));

        Throwable outcome = writeAndGetFailure(TestDataGenerator.generateBatch(BATCH_SIZE));

        verify(client).getConnection();
        assertSpilledNotLost(outcome);
    }

    @Test
    @DisplayName("a SQLException from executeBatch is spilled, not lost")
    void whenExecuteBatchFails_shouldSpill() throws Exception {
        Connection connection = mock(Connection.class);
        DatabaseMetaData meta = mock(DatabaseMetaData.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(client.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(meta);
        when(meta.supportsTransactions()).thenReturn(false);
        when(connection.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeBatch()).thenThrow(new SQLException("Connection refused", "08006"));

        Throwable outcome = writeAndGetFailure(TestDataGenerator.generateBatch(BATCH_SIZE));

        verify(ps).executeBatch();
        assertSpilledNotLost(outcome);
    }

    /**
     * A broken schema is not a hopeless batch: the operator fixes it and the next session's
     * {@code ensureSchema} succeeds, so the data must still be on disk by then.
     */
    @Test
    @DisplayName("a failure in ensureSchema is spilled, not lost")
    void whenEnsureSchemaFails_shouldSpill() throws Exception {
        doThrow(new IllegalArgumentException("Invalid database name: bad-db"))
                .when(schemaManager).ensureSchema(any());

        Throwable outcome = writeAndGetFailure(TestDataGenerator.generateBatch(BATCH_SIZE));

        verify(schemaManager).ensureSchema(client);
        assertSpilledNotLost(outcome);
    }

    /**
     * Rewrites the characterization that pinned the defect: before the fix the first
     * {@value #FAILURE_THRESHOLD} batches of an outage were lost and only the batch after the
     * breaker opened was spilled.
     */
    @Test
    @DisplayName("an outage spills every batch, before and after the breaker opens")
    void whenBackendIsDown_shouldSpillEveryBatchBeforeAndAfterBreakerOpens() throws Exception {
        when(client.getConnection())
                .thenThrow(new SQLTransientConnectionException(POOL_TIMEOUT, "08001"));

        int batches = FAILURE_THRESHOLD + 1;
        for (int i = 0; i < batches; i++) {
            Throwable outcome = writeAndGetFailure(TestDataGenerator.generateBatch(BATCH_SIZE));
            assertInstanceOf(SpilledToBufferException.class, outcome, "outcome of batch " + (i + 1));
        }

        assertEquals(0.0, counter("onec.log.events.lost"), "onec.log.events.lost");
        assertEquals((double) batches * BATCH_SIZE, counter("onec.log.events.spilled"),
                "onec.log.events.spilled");
        assertEquals(batches, spillWriter.listSpillFiles().size(), "published spill files");
        assertEquals(CircuitBreaker.State.OPEN, circuitBreaker.getState());
        // The last batch never reached the backend: the open breaker rejected it.
        verify(client, times(FAILURE_THRESHOLD)).getConnection();
    }

    /**
     * GitLab #113: a write the executor's shutdown interrupts is spilled, not lost.
     *
     * <p>In the starter every ClickHouse storage runs on the shared {@code storageExecutorService}, and the
     * starter's {@code @PreDestroy} calls {@code shutdownNow()} on it once the graceful wait is over,
     * interrupting writes still running. Here the write waits for a pooled connection, and the stub answers
     * the interrupt the way Hikari does: it restores the flag and fails with a {@code SQLException}. The
     * decorator's {@code exceptionally} stage then runs on that same interrupted executor thread. Red before
     * the fix: the spill's {@code FileChannel} closed itself ({@code ClosedByInterruptException}) and the
     * batch was counted lost.
     */
    @Test
    @DisplayName("a write interrupted by the executor shutdown is spilled, not lost (#113)")
    void whenExecutorShutdownInterruptsWrite_shouldSpill() throws Exception {
        CountDownLatch waitingForConnection = new CountDownLatch(1);
        when(client.getConnection()).thenAnswer(_ -> {
            waitingForConnection.countDown();
            try {
                new CountDownLatch(1).await();
                throw new AssertionError("nothing releases the pool; only the interrupt ends the wait");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("HikariPool-1 - Interrupted during connection acquisition", e);
            }
        });

        CompletableFuture<Void> result = fallback.writeEventLogDataAsync(TestDataGenerator.generateBatch(BATCH_SIZE));
        assertTrue(waitingForConnection.await(10, TimeUnit.SECONDS), "the write waits for a pooled connection");
        executor.shutdownNow();

        assertSpilledNotLost(failureOf(result));
    }

    private Throwable writeAndGetFailure(List<EventLogItem> batch) {
        return failureOf(fallback.writeEventLogDataAsync(batch));
    }

    private static Throwable failureOf(CompletableFuture<Void> result) {
        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> result.get(10, TimeUnit.SECONDS));
        return ExceptionUtils.unwrapCompletion(ex);
    }

    private void assertSpilledNotLost(Throwable outcome) throws IOException {
        double lost = counter("onec.log.events.lost");
        double spilled = counter("onec.log.events.spilled");
        List<Path> files = spillWriter.listSpillFiles();
        int itemsInSpill = files.isEmpty() ? 0 : spillWriter.read(files.getFirst()).size();
        assertAll("batch of " + BATCH_SIZE + " items must be spilled, not lost; decorator outcome = "
                        + outcome + " / cause = " + (outcome == null ? null : outcome.getCause()),
                () -> assertEquals(0.0, lost, "onec.log.events.lost"),
                () -> assertEquals(BATCH_SIZE, spilled, "onec.log.events.spilled"),
                () -> assertEquals(1, files.size(), "published spill files in " + spillDir),
                () -> assertEquals(BATCH_SIZE, itemsInSpill, "items in the spill file"),
                () -> assertInstanceOf(SpilledToBufferException.class, outcome, "decorator outcome"));
    }

    private double counter(String name) {
        Counter c = registry.find(name).tag("destination", DESTINATION).counter();
        return c == null ? 0.0 : c.count();
    }
}
