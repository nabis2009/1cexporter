package com.onec.log.exporter.clickhouse;

import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.exporter.retry.RetryStrategy;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.tripOpen;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ClickHouseStorageTest {

    @Mock
    private ClickHouseClient client;

    @Mock
    private ClickHouseSchemaManager schemaManager;

    @Mock
    private Logger logger;

    @Mock
    private Connection connection;

    @Mock
    private PreparedStatement preparedStatement;

    @Mock
    private ResultSet resultSet;

    @Mock
    private Statement statement;

    @Mock
    private DatabaseMetaData databaseMetaData;

    private ExecutorService executorService;
    private ClickHouseStorage storage;

    @BeforeEach
    void setUp() {
        executorService = Executors.newVirtualThreadPerTaskExecutor();
        lenient().when(client.getDatabaseName()).thenReturn("testdb");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (storage != null) {
            storage.close();
        }
        if (executorService != null) {
            executorService.close();
        }
    }

    private ClickHouseStorage.Dependencies deps(CircuitBreaker circuitBreaker, RetryStrategy retry) {
        return new ClickHouseStorage.Dependencies(client, schemaManager, circuitBreaker, retry,
                null, logger, executorService);
    }

    private ClickHouseStorage createStorage(CircuitBreaker circuitBreaker, ExponentialBackoffRetry retry) {
        return new ClickHouseStorage(deps(circuitBreaker, retry));
    }

    private ClickHouseStorage createStorageWithConcurrencyLimit(int maxConcurrentWrites) {
        return new ClickHouseStorage(deps(createCircuitBreaker(), createRetry(3, 10)), maxConcurrentWrites);
    }

    private CircuitBreaker createCircuitBreaker() {
        return CircuitBreaker.builder("test-clickhouse")
                .failureThreshold(5)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedCallsInHalfOpen(2)
                .build();
    }

    private ExponentialBackoffRetry createRetry(int maxAttempts, long baseDelayMs) {
        return new ExponentialBackoffRetry(maxAttempts, baseDelayMs, logger);
    }

    private void stubConnectionWithoutTransactions() throws SQLException {
        lenient().when(connection.getMetaData()).thenReturn(databaseMetaData);
        lenient().when(databaseMetaData.supportsTransactions()).thenReturn(false);
    }

    @Test
    @DisplayName("constructor should throw IllegalArgumentException when connection string is invalid")
    void constructor_whenConnectionStringIsInvalid_shouldThrowException() {
        assertThrows(IllegalArgumentException.class, () -> new ClickHouseStorage("invalid"));
    }

    @Nested
    @DisplayName("readEventLogPositionAsync")
    class ReadEventLogPosition {

        @Test
        @DisplayName("should return position on success")
        void success() throws Exception {
            when(client.getConnection()).thenReturn(connection);
            when(client.getDatabaseName()).thenReturn("testdb");
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
            when(preparedStatement.executeQuery()).thenReturn(resultSet);
            when(resultSet.next()).thenReturn(true);
            when(resultSet.getString("FileName")).thenReturn("24010100.lgp");
            when(resultSet.getLong("EndPosition")).thenReturn(5000L);
            when(resultSet.getLong("LgfEndPosition")).thenReturn(200L);
            when(resultSet.getLong("Id")).thenReturn(42L);

            storage = createStorage(createCircuitBreaker(), createRetry(3, 100));

            EventLogPosition position = storage.readEventLogPositionAsync().get();

            assertNotNull(position);
            assertEquals("24010100.lgp", position.getFileName());
            assertEquals(5000L, position.getEndPosition());
            assertEquals(200L, position.getLgfEndPosition());
            assertEquals(42L, position.getId());
            verify(schemaManager).ensureSchema(client);
        }

        @Test
        @DisplayName("should return null when no cursor exists (first launch)")
        void nullWhenNoCursor() throws Exception {
            when(client.getConnection()).thenReturn(connection);
            when(client.getDatabaseName()).thenReturn("testdb");
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
            when(preparedStatement.executeQuery()).thenReturn(resultSet);
            when(resultSet.next()).thenReturn(false);

            storage = createStorage(createCircuitBreaker(), createRetry(3, 100));

            EventLogPosition position = storage.readEventLogPositionAsync().get();

            assertNull(position);
        }

        @Test
        @DisplayName("should retry on SQLException and succeed on second attempt")
        void retryOnSqlException() throws Exception {
            when(client.getDatabaseName()).thenReturn("testdb");
            when(client.getConnection())
                    .thenThrow(new SQLException("Connection refused", "08001", 0))
                    .thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
            when(preparedStatement.executeQuery()).thenReturn(resultSet);
            when(resultSet.next()).thenReturn(true);
            when(resultSet.getString("FileName")).thenReturn("24010100.lgp");
            when(resultSet.getLong("EndPosition")).thenReturn(1000L);
            when(resultSet.getLong("LgfEndPosition")).thenReturn(100L);
            when(resultSet.getLong("Id")).thenReturn(1L);

            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));

            EventLogPosition position = storage.readEventLogPositionAsync().get();

            assertNotNull(position);
            assertEquals("24010100.lgp", position.getFileName());
            assertEquals(1000L, position.getEndPosition());
            verify(client, times(2)).getConnection();
        }

        @Test
        @DisplayName("should fail with CircuitBreakerOpenException when circuit breaker is open")
        void circuitBreakerOpen() {
            when(client.getDatabaseName()).thenReturn("testdb");

            CircuitBreaker circuitBreaker = createCircuitBreaker();
            tripOpen(circuitBreaker);
            assertEquals(CircuitBreaker.State.OPEN, circuitBreaker.getState());

            storage = createStorage(circuitBreaker, createRetry(3, 10));

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.readEventLogPositionAsync().get());

            assertInstanceOf(RetryExhaustedException.class, ex.getCause());
            assertInstanceOf(CircuitBreakerOpenException.class, ex.getCause().getCause());
        }

        @Test
        @DisplayName("should fail with RetryExhaustedException when all attempts are exhausted")
        void retryExhausted() throws Exception {
            when(client.getDatabaseName()).thenReturn("testdb");
            when(client.getConnection())
                    .thenThrow(new SQLException("Connection refused"))
                    .thenThrow(new SQLException("Connection refused"))
                    .thenThrow(new SQLException("Connection refused"));

            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.readEventLogPositionAsync().get());

            assertInstanceOf(RetryExhaustedException.class, ex.getCause());
            verify(client, times(3)).getConnection();
        }

        @Test
        @DisplayName("should throw CompletionException wrapping RetryExhaustedException on SQLException")
        void sqlException_shouldThrowCompletionException() throws SQLException {
            var sqlException = new SQLException("DB Error");
            when(client.getDatabaseName()).thenReturn("testdb");
            when(client.getConnection()).thenThrow(sqlException);

            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));

            var future = storage.readEventLogPositionAsync();

            var ex = assertThrows(ExecutionException.class, future::get);
            assertInstanceOf(RetryExhaustedException.class, ex.getCause());
            assertEquals(sqlException, ex.getCause().getCause());
        }
    }

    @Nested
    @DisplayName("writeEventLogDataAsync")
    class WriteEventLogData {

        @BeforeEach
        void setUpWrite() throws SQLException {
            stubConnectionWithoutTransactions();
            lenient().when(client.getDatabaseName()).thenReturn("testdb");
        }

        @Test
        @DisplayName("should insert data when successful")
        void whenSuccessful_shouldInsertData() throws Exception {
            var items = List.of(TestDataGenerator.createMinimal());
            when(client.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));
            storage.writeEventLogDataAsync(items).join();

            verify(schemaManager).ensureSchema(client);
            verify(client).getConnection();
            // Cursor persistence is decoupled from the write (exporter watermark), so only the
            // data INSERT statement is prepared and closed.
            verify(connection, times(1)).prepareStatement(anyString());
            verify(preparedStatement).addBatch();
            verify(preparedStatement).executeBatch();
            verify(preparedStatement, times(1)).close();
            verify(connection).close();
        }

        @Test
        @DisplayName("should do nothing when entities list is empty")
        void whenEntitiesListIsEmpty_shouldDoNothing() {
            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));
            storage.writeEventLogDataAsync(Collections.emptyList()).join();

            verifyNoInteractions(schemaManager);
            verifyNoMoreInteractions(ignoreStubs(client));
        }

        @Test
        @DisplayName("should throw CompletionException when SQL exception on batch execute")
        void whenSqlExceptionOnBatchExecute_shouldThrowCompletionException() throws SQLException {
            var items = List.of(TestDataGenerator.createMinimal());
            var sqlException = new SQLException("Batch failed");
            when(client.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
            doThrow(sqlException).when(preparedStatement).executeBatch();

            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));
            var future = storage.writeEventLogDataAsync(items);

            var ex = assertThrows(CompletionException.class, future::join);
            assertTrue(ex.getMessage().contains("Failed to write 1 event log items"));
            assertEquals(sqlException, ex.getCause().getCause());
        }

        /**
         * With the spill buffer on, a failed write is logged only by the spill's one-line WARN, which
         * prints the failure's message and no stack trace. The message is therefore the only place the
         * operator learns why ClickHouse did not accept the batch.
         */
        @Test
        @DisplayName("a failed batch names the driver's reason, SQLState and error code")
        void whenExecuteBatchFails_shouldKeepDriverReasonSqlStateAndCode() throws SQLException {
            var items = List.of(TestDataGenerator.createMinimal());
            var driverException = new SQLException(
                    "Code: 60. DB::Exception: Unknown table expression identifier 'EventLogItems'", "22000", 60);
            when(client.getConnection()).thenReturn(connection);
            when(connection.getMetaData()).thenReturn(databaseMetaData);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
            doThrow(driverException).when(preparedStatement).executeBatch();

            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));
            var future = storage.writeEventLogDataAsync(items);

            var ex = assertThrows(CompletionException.class, future::join);
            var failure = assertInstanceOf(SQLException.class, ex.getCause());
            assertAll(
                    () -> assertTrue(failure.getMessage().contains("Unknown table expression identifier"),
                            failure.getMessage()),
                    () -> assertTrue(failure.getMessage().contains("SQLState=22000"), failure.getMessage()),
                    () -> assertTrue(failure.getMessage().contains("ErrorCode=60"), failure.getMessage()),
                    () -> assertEquals("22000", failure.getSQLState()),
                    () -> assertEquals(60, failure.getErrorCode()),
                    () -> assertSame(driverException, failure.getCause()));
        }

        @Test
        @DisplayName("ensureSchema should be called only once across multiple writes")
        void ensureSchema_shouldBeCalledOnlyOnce() throws SQLException {
            var items = List.of(TestDataGenerator.createMinimal());
            when(client.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));
            storage.writeEventLogDataAsync(items).join();
            storage.writeEventLogDataAsync(items).join();

            verify(schemaManager).ensureSchema(client);
            verify(client, times(2)).getConnection();
            // 1 data INSERT per write (cursor persistence is decoupled from the write).
            verify(connection, times(2)).prepareStatement(anyString());
        }
    }

    @Nested
    @DisplayName("close")
    class Close {

        @Test
        @DisplayName("should close client")
        void shouldCloseClient() throws Exception {
            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));

            storage.close();
            storage = null;

            verify(client).close();
        }

        @Test
        @DisplayName("should be idempotent when called multiple times")
        void whenCalledMultipleTimes_shouldBeIdempotent() throws Exception {
            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));

            storage.close();
            storage.close();
            storage.close();
            storage = null;

            verify(client, times(1)).close();
        }

        @Test
        @DisplayName("writeEventLogDataAsync after close should return failed future")
        void writeAfterClose_shouldReturnFailedFuture() throws Exception {
            storage = createStorage(createCircuitBreaker(), createRetry(3, 10));
            storage.close();

            var items = List.of(TestDataGenerator.createMinimal());
            CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

            assertTrue(future.isCompletedExceptionally());
            ExecutionException ex = assertThrows(ExecutionException.class, future::get);
            assertInstanceOf(ClickHouseStorageException.class, ex.getCause());
            assertTrue(ex.getCause().getMessage().contains("closed"));
            storage = null;
        }

        @Test
        @DisplayName("should close executor service when storage owns executor")
        void whenOwnsExecutor_shouldCloseExecutorService() throws Exception {
            ClickHouseStorage ownedStorage = new ClickHouseStorage(
                    new ClickHouseStorage.Dependencies(client, schemaManager, createCircuitBreaker(),
                            createRetry(3, 10), null, logger, null));

            ownedStorage.close();

            verify(client).close();
        }

        @Test
        @DisplayName("should NOT close external executor service when storage does not own it")
        void whenNotOwnsExecutor_shouldNotCloseExecutorService() throws Exception {
            ExecutorService externalExecutor = Executors.newVirtualThreadPerTaskExecutor();

            ClickHouseStorage sharedStorage = new ClickHouseStorage(
                    new ClickHouseStorage.Dependencies(client, schemaManager, createCircuitBreaker(),
                            createRetry(3, 10), null, logger, externalExecutor));

            sharedStorage.close();

            assertFalse(externalExecutor.isShutdown(),
                    "External ExecutorService should NOT be shut down when ownsExecutor is false");

            externalExecutor.close();
        }
    }

    @Nested
    @DisplayName("constructor")
    class Constructor {

        @Test
        @DisplayName("should create own executor when none provided")
        void withoutExternalExecutor_shouldCreateOwnExecutor() throws Exception {
            ClickHouseStorage storageWithOwned = new ClickHouseStorage(
                    new ClickHouseStorage.Dependencies(client, schemaManager, createCircuitBreaker(),
                            createRetry(3, 10), null, logger, null));

            storageWithOwned.close();

            verify(client).close();
        }

        @Test
        @DisplayName("should use default max concurrent writes when zero or negative")
        void shouldUseDefaultMaxConcurrentWritesWhenZeroOrNegative() throws Exception {
            ClickHouseStorage storageWithZero = createStorageWithConcurrencyLimit(0);
            ClickHouseStorage storageWithNegative = createStorageWithConcurrencyLimit(-5);

            assertNotNull(storageWithZero);
            assertNotNull(storageWithNegative);

            storageWithZero.close();
            storageWithNegative.close();
        }
    }

    @Nested
    @DisplayName("ConcurrencyLimit")
    class ConcurrencyLimitTests {

        @BeforeEach
        void setUpConcurrency() throws SQLException {
            stubConnectionWithoutTransactions();
        }

        @Test
        @DisplayName("should limit concurrent writes to maxConcurrentWrites")
        void shouldLimitConcurrentWrites() throws Exception {
            int maxConcurrent = 2;
            storage = createStorageWithConcurrencyLimit(maxConcurrent);

            AtomicInteger currentConcurrent = new AtomicInteger(0);
            AtomicInteger maxObservedConcurrent = new AtomicInteger(0);
            CountDownLatch firstBatchStarted = new CountDownLatch(maxConcurrent);
            CountDownLatch canProceed = new CountDownLatch(1);

            when(client.getConnection()).thenAnswer(_ -> {
                int concurrent = currentConcurrent.incrementAndGet();
                maxObservedConcurrent.updateAndGet(max -> Math.max(max, concurrent));
                firstBatchStarted.countDown();
                canProceed.await();
                currentConcurrent.decrementAndGet();
                return connection;
            });
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                futures.add(storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal())));
            }

            assertTrue(firstBatchStarted.await(5, TimeUnit.SECONDS),
                    "First batch should start within timeout");
            canProceed.countDown();

            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

            assertTrue(maxObservedConcurrent.get() <= maxConcurrent,
                    "Max concurrent writes (" + maxObservedConcurrent.get()
                            + ") should not exceed limit (" + maxConcurrent + ")");
        }

        @Test
        @DisplayName("should block second write when semaphore is exhausted")
        void shouldBlockSecondWriteWhenSemaphoreExhausted() throws Exception {
            storage = createStorageWithConcurrencyLimit(1);

            CountDownLatch firstWriteStarted = new CountDownLatch(1);
            CountDownLatch canProceed = new CountDownLatch(1);

            when(client.getConnection()).thenAnswer(_ -> {
                firstWriteStarted.countDown();
                canProceed.await();
                return connection;
            });
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

            CompletableFuture<Void> firstFuture =
                    storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal()));
            firstWriteStarted.await(1, TimeUnit.SECONDS);

            CompletableFuture<Void> secondFuture =
                    storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal()));

            assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> secondFuture.get(100, TimeUnit.MILLISECONDS),
                    "Second write should be blocked waiting for semaphore");

            secondFuture.cancel(true);

            canProceed.countDown();
            firstFuture.join();

            assertTrue(secondFuture.isCancelled() || secondFuture.isCompletedExceptionally());
        }

        @Test
        @DisplayName("should restore interrupt flag when InterruptedException during acquire")
        void shouldRestoreInterruptFlagOnInterruptedException() {
            AtomicBoolean interruptFlagRestored = new AtomicBoolean(false);

            try (ExecutorService interruptingExecutor = Executors.newThreadPerTaskExecutor(r ->
                    Thread.ofVirtual().unstarted(() -> {
                        Thread.currentThread().interrupt();
                        try {
                            r.run();
                        } finally {
                            interruptFlagRestored.set(Thread.currentThread().isInterrupted());
                        }
                    }))) {
                storage = new ClickHouseStorage(
                        new ClickHouseStorage.Dependencies(client, schemaManager, createCircuitBreaker(),
                                createRetry(3, 10), null, logger, interruptingExecutor), 1);

                var future = storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal()));

                var ex = assertThrows(ExecutionException.class,
                        () -> future.get(5, TimeUnit.SECONDS));
                assertInstanceOf(InterruptedException.class, ex.getCause());
                assertTrue(interruptFlagRestored.get(),
                        "Thread interrupt flag should be restored after InterruptedException");
            }
        }
    }

    /**
     * Write concurrency must never exceed what the pool can serve (#10).
     *
     * <p>The semaphore is per storage instance, the HikariCP pool is shared per
     * {@code (url, database)} and created by whoever connects first. Letting more writers through
     * than there are connections does not add throughput — it turns the excess into
     * {@code getConnection()} waits of up to {@code poolConnectionTimeoutMs} (30 s), which arrive as
     * {@code SQLException} and are counted by the circuit breaker as backend failures. A healthy
     * ClickHouse can be declared down that way.
     */
    @Nested
    @DisplayName("Write concurrency vs connection pool")
    @ExtendWith(MockitoExtension.class)
    class ConcurrencyClamping {

        @Mock
        private ClickHouseClient client;

        @Mock
        private Logger logger;

        @Test
        @DisplayName("clamps to poolMaxSize - 1, keeping one connection for the cursor")
        void clampsConfiguredConcurrencyToPoolSize() {
            when(client.getEffectiveMaxPoolSize()).thenReturn(10);
            when(client.getPoolRefCount()).thenReturn(1);

            // The shipped defaults: maxConcurrentWrites=20 against poolMaxSize=10.
            assertEquals(9, ClickHouseStorage.clampToPool(20, client, logger));
            verify(logger).warn(anyString(), eq(20), eq(9), eq(10), eq(1));
        }

        @Test
        @DisplayName("leaves a configuration that already fits alone")
        void doesNotClampWhenWithinPool() {
            when(client.getEffectiveMaxPoolSize()).thenReturn(10);
            when(client.getPoolRefCount()).thenReturn(1);

            assertEquals(5, ClickHouseStorage.clampToPool(5, client, logger));
            verify(logger, never()).warn(anyString(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("never drops below one permit even with a single-connection pool")
        void clampsToAtLeastOne() {
            when(client.getEffectiveMaxPoolSize()).thenReturn(1);
            when(client.getPoolRefCount()).thenReturn(1);

            assertEquals(1, ClickHouseStorage.clampToPool(20, client, logger));
        }

        /**
         * The per-instance reserve cannot cover several storages sharing one pool — each sees only
         * its own concurrency. That case is reported rather than capped, and the ref count has to be
         * in the message: without it the operator has no way to tell why writers queue on a
         * configuration that looks correct in isolation.
         */
        @Test
        @DisplayName("warns when several storages share the pool, without capping")
        void warnsWhenPoolIsSharedBySeveralStorages() {
            when(client.getEffectiveMaxPoolSize()).thenReturn(10);
            when(client.getPoolRefCount()).thenReturn(3);
            when(client.getDatabaseName()).thenReturn("infobase");

            assertEquals(5, ClickHouseStorage.clampToPool(5, client, logger),
                    "a shared pool is a warning, not a cap: this instance's own limit is legitimate");
            verify(logger).warn(anyString(), eq(3), eq("infobase"), eq(10), eq(5), eq(15));
        }

        @Test
        @DisplayName("stays quiet when the shared pool is big enough for everyone")
        void doesNotWarnWhenSharedPoolFitsAllStorages() {
            when(client.getEffectiveMaxPoolSize()).thenReturn(20);
            when(client.getPoolRefCount()).thenReturn(2);

            assertEquals(5, ClickHouseStorage.clampToPool(5, client, logger));
            verify(logger, never()).warn(anyString(), any(), any(), any(), any(), any());
        }
    }
}
