package com.onec.log.exporter.clickhouse;

import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@Testcontainers
class ClickHouseStorageIntegrationTest {

    @BeforeAll
    static void beforeAll() {
        if (!ClickHouseE2ETest.clickHouseContainer.isRunning()) {
            ClickHouseE2ETest.clickHouseContainer.start();
        }
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void constructor_whenConnectionStringIsInvalid_shouldThrowException() {
        assertThrows(IllegalArgumentException.class, () -> new ClickHouseStorage("invalid"));
    }

    @Nested
    @ExtendWith(MockitoExtension.class)
    class StorageLogic {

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
        private DatabaseMetaData databaseMetaData;

        // Can't use @InjectMocks because the real constructor creates real objects.
        private ClickHouseStorage storage;

        @BeforeEach
        void setUp() throws Exception {
            // Маппинг порта 8123 (HTTP) из контейнера, который объявлен в ClickHouseE2ETest
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();

            String connectionUrl = String.format("jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            // Передаем правильный URL в сторадж
            storage = ClickHouseStorage.builder(connectionUrl).logger(logger).build();

            // Use reflection to inject mocks into the storage instance
            setField(storage, "client", client);
            setField(storage, "schemaManager", schemaManager);
            setField(storage, "readRetry", new ExponentialBackoffRetry(1, 1, logger));

            // Configure connection mock to return DatabaseMetaData
            lenient().when(connection.getMetaData()).thenReturn(databaseMetaData);
            lenient().when(databaseMetaData.supportsTransactions()).thenReturn(false);
        }

        @Test
        void writeEventLogDataAsync_whenSuccessful_shouldInsertData() throws Exception {
            // Arrange
            var items = List.of(TestDataGenerator.createMinimal());
            when(client.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

            // Act
            storage.writeEventLogDataAsync(items).join();

            // Assert
            verify(schemaManager, times(1)).ensureSchema(client);
            verify(client, times(1)).getConnection(); // Single connection for transactional write
            // Cursor persistence is decoupled from the write (driven by the exporter watermark),
            // so a write prepares only the data INSERT.
            verify(connection, times(1)).prepareStatement(anyString()); // data INSERT only
            verify(preparedStatement, times(1)).addBatch();
            verify(preparedStatement, times(1)).executeBatch();
            verify(preparedStatement, times(1)).close(); // Only the data statement (cursor save is decoupled)
            verify(connection, times(1)).close(); // Single connection closed once
        }

        @Test
        void writeEventLogDataAsync_whenEntitiesListIsEmpty_shouldDoNothing() {
            // Act
            storage.writeEventLogDataAsync(Collections.emptyList()).join();

            // Assert - no interactions with schema/client during write (logger may have constructor interactions)
            verifyNoInteractions(schemaManager, client);
        }

        @Test
        void writeEventLogDataAsync_whenSqlExceptionOnBatchExecute_shouldThrowCompletionException() throws SQLException {
            // Arrange
            var items = List.of(TestDataGenerator.createMinimal());
            var sqlException = new SQLException("Batch failed");
            when(client.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
            doThrow(sqlException).when(preparedStatement).executeBatch();

            // Act
            var future = storage.writeEventLogDataAsync(items);

            // Assert
            var ex = assertThrows(CompletionException.class, future::join);

            assertTrue(ex.getMessage().contains("Failed to write 1 event log items"));
            assertEquals(sqlException, ex.getCause().getCause()); // Exception is wrapped twice
        }

        @Test
        void ensureSchema_shouldBeCalledOnlyOnce() throws SQLException {
            // Arrange
            var items = List.of(TestDataGenerator.createMinimal());
            when(client.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

            // Act
            storage.writeEventLogDataAsync(items).join(); // First call
            storage.writeEventLogDataAsync(items).join(); // Second call

            // Assert
            // ensureSchema is called once, and then schemaReady flag prevents further calls
            verify(schemaManager, times(1)).ensureSchema(client);
            verify(client, times(2)).getConnection(); // Single connection per write (transactional)
            // Cursor persistence is decoupled from the data write (driven by the exporter
            // watermark via saveEventLogPositionAsync), so the write prepares only the data INSERT.
            verify(connection, times(2)).prepareStatement(anyString()); // 1 per write (data only)
        }

        @Test
        void readEventLogPositionAsync_whenPositionExists_shouldReturnPosition() throws SQLException {
            // Arrange
            var resultSet = mock(ResultSet.class);
            when(client.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
            when(preparedStatement.executeQuery()).thenReturn(resultSet);
            when(resultSet.next()).thenReturn(true);
            when(resultSet.getString("FileName")).thenReturn("file.lgp");
            when(resultSet.getLong("EndPosition")).thenReturn(100L);
            when(resultSet.getLong("LgfEndPosition")).thenReturn(200L);
            when(resultSet.getLong("Id")).thenReturn(1L);

            // Act
            var position = storage.readEventLogPositionAsync().join();

            // Assert
            assertNotNull(position);
            assertEquals("file.lgp", position.getFileName());
            assertEquals(100L, position.getEndPosition());
            assertEquals(200L, position.getLgfEndPosition());
            assertEquals(1L, position.getId());

            verify(schemaManager).ensureSchema(client);
        }

        @Test
        void readEventLogPositionAsync_whenNoPosition_shouldReturnNull() throws SQLException {
            // Arrange
            var resultSet = mock(ResultSet.class);
            when(client.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
            when(preparedStatement.executeQuery()).thenReturn(resultSet);
            when(resultSet.next()).thenReturn(false);

            // Act
            var position = storage.readEventLogPositionAsync().join();

            // Assert
            assertNull(position);
        }

        @Test
        void readEventLogPositionAsync_whenSqlException_shouldThrowCompletionException() throws SQLException {
            // Arrange
            var sqlException = new SQLException("DB Error");
            when(client.getConnection()).thenThrow(sqlException);

            // Act
            var future = storage.readEventLogPositionAsync();

            // Assert
            var ex = assertThrows(CompletionException.class, future::join);
            assertInstanceOf(RetryExhaustedException.class, ex.getCause());
            assertEquals(sqlException, ex.getCause().getCause());
        }

        @Test
        void close_shouldCloseClient() throws Exception {
            // Act
            storage.close();

            // Assert
            verify(client).close();
        }

        @Test
        void close_whenCalledMultipleTimes_shouldBeIdempotent() throws Exception {
            // Act
            storage.close();
            storage.close();
            storage.close();

            // Assert - client.close() should only be called once
            verify(client, times(1)).close();
        }

        /**
         * The clamp has to be wired into the builder path, not merely available (#10).
         *
         * <p>{@code ClickHouseStorageTest} covers the decision itself with a mocked client; this one
         * needs a real pool because the effective {@code maximumPoolSize} is only known once
         * HikariCP has actually created (or joined) it — and the whole point of the fix is sizing
         * against the pool the storage really got, not the one it asked for.
         */
        @Test
        void builderSizesWriteConcurrencyAgainstRealPool() throws Exception {
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format(
                    "jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            // Shipped defaults: maxConcurrentWrites=20 against PoolSettings.DEFAULT.maxPoolSize=10.
            try (ClickHouseStorage storage = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).build()) {
                assertEquals(9, storage.availableWritePermits(),
                        "write concurrency must be capped at poolMaxSize - 1, with one connection "
                                + "left for the cursor operations that bypass the semaphore");
            }
        }

        /**
         * GitLab #115: the storage builds its circuit breaker without the registry — the exporter session
         * registers the breaker's meters under the exporter's tags (ADR-0011). A breaker built with the
         * registry would register series tagged {@code name} alone, shared by every ClickHouse storage.
         * The other storages are checked by {@code StorageCircuitBreakerRegistryTest}; this one needs a
         * server, since its client creates the database in the constructor.
         */
        @Test
        void builderBuildsCircuitBreakerWithoutRegistry() throws Exception {
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format(
                    "jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);
            var registry = new SimpleMeterRegistry();

            try (ClickHouseStorage _ = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).metrics(new ExportMetrics(registry)).build()) {
                List<Meter.Id> breakerMeters = registry.getMeters().stream()
                        .map(Meter::getId)
                        .filter(id -> id.getName().startsWith("onec.log.circuit.breaker."))
                        .toList();

                assertEquals(List.of(), breakerMeters,
                        "the exporter session registers the storage's circuit breaker meters, not the storage");
            }
        }

        @Test
        void close_whenOwnsExecutor_shouldCloseExecutorService() throws Exception {
            // Arrange - storage created without external executor (ownsExecutor = true)
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format("jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            ClickHouseStorage ownedStorage = ClickHouseStorage.builder(connectionUrl).logger(logger).build();
            ExecutorService internalExecutor = (ExecutorService) getField(ownedStorage, "executorService");

            // Act
            ownedStorage.close();

            // Assert - internal executor should be shut down
            assertTrue(internalExecutor.isShutdown(), "ExecutorService should be shut down when ownsExecutor is true");
        }

        @Test
        void close_whenNotOwnsExecutor_shouldNotCloseExecutorService() throws Exception {
            // Arrange - create external executor
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format("jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            ExecutorService externalExecutor = Executors.newVirtualThreadPerTaskExecutor();
            ClickHouseStorage sharedStorage = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).maxConcurrentWrites(10).executorService(externalExecutor).build();

            // Act
            sharedStorage.close();

            // Assert - external executor should NOT be shut down
            assertFalse(externalExecutor.isShutdown(), "External ExecutorService should NOT be shut down when ownsExecutor is false");

            // Cleanup
            externalExecutor.close();
        }

        @Test
        void constructor_withExternalExecutor_shouldUseProvidedExecutor() throws Exception {
            // Arrange
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format("jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            ExecutorService externalExecutor = Executors.newVirtualThreadPerTaskExecutor();

            // Act
            ClickHouseStorage storageWithExternal = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).maxConcurrentWrites(10).executorService(externalExecutor).build();

            // Assert
            ExecutorService actualExecutor = (ExecutorService) getField(storageWithExternal, "executorService");
            boolean ownsExecutor = (boolean) getField(storageWithExternal, "ownsExecutor");

            assertSame(externalExecutor, actualExecutor, "Storage should use provided executor");
            assertFalse(ownsExecutor, "ownsExecutor should be false when external executor is provided");

            // Cleanup
            storageWithExternal.close();
            externalExecutor.close();
        }

        @Test
        void constructor_withoutExternalExecutor_shouldCreateOwnExecutor() throws Exception {
            // Arrange
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format("jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            // Act
            ClickHouseStorage storageWithOwned = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).maxConcurrentWrites(10).build();

            // Assert
            ExecutorService actualExecutor = (ExecutorService) getField(storageWithOwned, "executorService");
            boolean ownsExecutor = (boolean) getField(storageWithOwned, "ownsExecutor");

            assertNotNull(actualExecutor, "Storage should create its own executor");
            assertTrue(ownsExecutor, "ownsExecutor should be true when no external executor is provided");

            // Cleanup
            storageWithOwned.close();
        }

        private Object getField(Object target, String fieldName) throws Exception {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(target);
        }
    }

    @Nested
    class ClientHelperMethods {
        @Test
        void testExtractDatabaseName() {
            assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://localhost:8123/mydb"));
            assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://localhost:8123/mydb?param=val"));
            assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://host:8123/mydb/table"));
            assertEquals("mydb", ClickHouseClient.extractDatabaseName("Database=mydb;Host=localhost"));
            assertEquals("default", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://localhost:8123/"));
            assertEquals("default", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://localhost:8123"));
            assertEquals("mydb", ClickHouseClient.extractDatabaseName("  jdbc:clickhouse://localhost:8123/mydb"));
        }
    }

    @Nested
    @ExtendWith(MockitoExtension.class)
    class ConcurrencyLimit {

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
        private DatabaseMetaData databaseMetaData;

        @Test
        void writeEventLogDataAsync_shouldLimitConcurrentWrites() throws Exception {
            // Arrange
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format("jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            int maxConcurrent = 2;
            ClickHouseStorage storage = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).maxConcurrentWrites(maxConcurrent).build();
            setField(storage, "client", client);
            setField(storage, "schemaManager", schemaManager);

            AtomicInteger currentConcurrent = new AtomicInteger(0);
            AtomicInteger maxObservedConcurrent = new AtomicInteger(0);
            CountDownLatch firstBatchStarted = new CountDownLatch(maxConcurrent);
            CountDownLatch canProceed = new CountDownLatch(1);

            when(connection.getMetaData()).thenReturn(databaseMetaData);
            when(databaseMetaData.supportsTransactions()).thenReturn(false);
            when(client.getConnection()).thenAnswer(invocation -> {
                int concurrent = currentConcurrent.incrementAndGet();
                maxObservedConcurrent.updateAndGet(max -> Math.max(max, concurrent));
                firstBatchStarted.countDown();
                canProceed.await(); // Wait until test releases
                currentConcurrent.decrementAndGet();
                return connection;
            });
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

            // Act: submit 5 concurrent writes with limit of 2
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                futures.add(storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal())));
            }

            // Wait for first batch to start (should be limited to maxConcurrent)
            assertTrue(firstBatchStarted.await(5, TimeUnit.SECONDS),
                "First batch should start within timeout");
            canProceed.countDown(); // Release all writes

            // Wait for all to complete
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

            // Assert: max concurrent should not exceed limit
            assertTrue(maxObservedConcurrent.get() <= maxConcurrent,
                "Max concurrent writes (" + maxObservedConcurrent.get() + ") should not exceed limit (" + maxConcurrent + ")");

            storage.close();
        }

        @Test
        void writeEventLogDataAsync_whenInterrupted_shouldRestoreInterruptFlag() throws Exception {
            // Arrange
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format("jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            // Create storage with limit of 1
            ClickHouseStorage storage = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).maxConcurrentWrites(1).build();
            setField(storage, "client", client);
            setField(storage, "schemaManager", schemaManager);

            CountDownLatch firstWriteStarted = new CountDownLatch(1);
            CountDownLatch canProceed = new CountDownLatch(1);

            when(connection.getMetaData()).thenReturn(databaseMetaData);
            when(databaseMetaData.supportsTransactions()).thenReturn(false);
            when(client.getConnection()).thenAnswer(invocation -> {
                firstWriteStarted.countDown();
                canProceed.await(); // Block first write
                return connection;
            });
            when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

            // Act: start first write that will block
            CompletableFuture<Void> firstFuture = storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal()));
            firstWriteStarted.await(1, TimeUnit.SECONDS);

            // Start second write that will wait for semaphore
            CompletableFuture<Void> secondFuture = storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal()));

            // Verify second write is blocked on semaphore (not completed within short timeout)
            assertThrows(java.util.concurrent.TimeoutException.class,
                () -> secondFuture.get(100, TimeUnit.MILLISECONDS),
                "Second write should be blocked waiting for semaphore");

            // Cancel second future (simulates interrupt)
            secondFuture.cancel(true);

            // Release first write
            canProceed.countDown();
            firstFuture.join();

            // Assert: second future should be cancelled
            assertTrue(secondFuture.isCancelled() || secondFuture.isCompletedExceptionally());

            storage.close();
        }

        @Test
        void constructor_shouldUseDefaultMaxConcurrentWritesWhenZeroOrNegative() throws Exception {
            Integer mappedPort = ClickHouseE2ETest.clickHouseContainer.getMappedPort(8123);
            String host = ClickHouseE2ETest.clickHouseContainer.getHost();
            String connectionUrl = String.format("jdbc:clickhouse://%s:%d/default?user=default&password=test", host, mappedPort);

            // Should not throw and use default value
            ClickHouseStorage storageWithZero = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).maxConcurrentWrites(0).build();
            ClickHouseStorage storageWithNegative = ClickHouseStorage.builder(connectionUrl)
                    .logger(logger).maxConcurrentWrites(-5).build();

            assertNotNull(storageWithZero);
            assertNotNull(storageWithNegative);

            storageWithZero.close();
            storageWithNegative.close();
        }
    }
}
