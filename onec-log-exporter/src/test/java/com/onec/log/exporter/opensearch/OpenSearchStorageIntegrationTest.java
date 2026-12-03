package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.AbstractOpenSearchE2ETest;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class OpenSearchStorageIntegrationTest extends AbstractOpenSearchE2ETest {

    private static final int WRITE_TIMEOUT_SEC = 30;
    private static final int READ_TIMEOUT_SEC = 10;
    private static final LocalDateTime BASE_DATE_TIME = TestDataGenerator.DEFAULT_DATE_TIME;

    private OpenSearchStorage storage;

    @BeforeEach
    void setUp() {
        assertTrue(openSearchContainer.isRunning(), "OpenSearch container should be running");
    }

    @AfterEach
    void tearDown() {
        if (storage != null) {
            storage.close();
        }
    }

    @Test
    void shouldWriteAndReadEventsSuccessfully() throws Exception {
        storage = createStorage();

        List<EventLogItem> items = createTestItems(10);

        storage.writeEventLogDataAsync(items).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
        storage.saveEventLogPositionAsync(new EventLogPosition(items.getLast().getFileName(), items.getLast().getEndPosition(), items.getLast().getLgfEndPosition(), items.getLast().getId())).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        EventLogPosition position = storage.readEventLogPositionAsync().get(READ_TIMEOUT_SEC, TimeUnit.SECONDS);

        assertNotNull(position, "Position should be saved after write");
        assertEquals(items.getLast().getFileName(), position.getFileName());
        assertEquals(items.getLast().getEndPosition(), position.getEndPosition());
    }

    @Test
    void shouldHandleEmptyList() {
        storage = createStorage();

        assertDoesNotThrow(() -> storage.writeEventLogDataAsync(List.of()).get(READ_TIMEOUT_SEC, TimeUnit.SECONDS));
        assertDoesNotThrow(() -> storage.writeEventLogDataAsync(null).get(READ_TIMEOUT_SEC, TimeUnit.SECONDS));
    }

    @Test
    void shouldGroupByMonth() throws Exception {
        storage = createStorage("M");

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1)
                        .fileName("test_1.lgp")
                        .endPosition(100)
                        .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0))
                        .build(),
                TestDataGenerator.builder()
                        .id(2)
                        .fileName("test_2.lgp")
                        .endPosition(200)
                        .dateTime(LocalDateTime.of(2024, 2, 15, 10, 0))
                        .build()
        );

        storage.writeEventLogDataAsync(items).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
        storage.saveEventLogPositionAsync(new EventLogPosition(items.getLast().getFileName(), items.getLast().getEndPosition(), items.getLast().getLgfEndPosition(), items.getLast().getId())).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        EventLogPosition position = storage.readEventLogPositionAsync().get(READ_TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(position, "Position should be saved");
        assertEquals(2L, position.getId());
    }

    @Test
    void shouldGroupByDay() throws Exception {
        storage = createStorage("D");

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1)
                        .fileName("test_1.lgp")
                        .endPosition(100)
                        .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0))
                        .build(),
                TestDataGenerator.builder()
                        .id(2)
                        .fileName("test_2.lgp")
                        .endPosition(200)
                        .dateTime(LocalDateTime.of(2024, 1, 16, 10, 0))
                        .build()
        );

        storage.writeEventLogDataAsync(items).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
        storage.saveEventLogPositionAsync(new EventLogPosition(items.getLast().getFileName(), items.getLast().getEndPosition(), items.getLast().getLgfEndPosition(), items.getLast().getId())).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        EventLogPosition position = storage.readEventLogPositionAsync().get(READ_TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(position, "Position should be saved");
        assertEquals(2L, position.getId());
    }

    @Test
    void shouldGroupByHour() throws Exception {
        storage = createStorage("H");

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1)
                        .fileName("test_1.lgp")
                        .endPosition(100)
                        .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0))
                        .build(),
                TestDataGenerator.builder()
                        .id(2)
                        .fileName("test_2.lgp")
                        .endPosition(200)
                        .dateTime(LocalDateTime.of(2024, 1, 15, 11, 0))
                        .build()
        );

        storage.writeEventLogDataAsync(items).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
        storage.saveEventLogPositionAsync(new EventLogPosition(items.getLast().getFileName(), items.getLast().getEndPosition(), items.getLast().getLgfEndPosition(), items.getLast().getId())).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        EventLogPosition position = storage.readEventLogPositionAsync().get(READ_TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(position, "Position should be saved");
        assertEquals(2L, position.getId());
    }

    @Test
    void shouldReturnClosedCircuitBreakerInitially() {
        storage = createStorage();

        assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
    }

    @Test
    void shouldWriteToSecondNodeWhenFirstIsUnavailable() throws Exception {
        List<OpenSearchNode> nodes = List.of(
                new OpenSearchNode("http://localhost:19999", AuthenticationType.NONE, null, null, null, null),
                new OpenSearchNode(getOpenSearchUrl(), AuthenticationType.NONE, null, null, null, null)
        );

        storage = createStorageWithNodes(nodes, Duration.ofSeconds(5));

        List<EventLogItem> items = createTestItems(5);

        storage.writeEventLogDataAsync(items).get(60, TimeUnit.SECONDS);

        // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
        storage.saveEventLogPositionAsync(new EventLogPosition(items.getLast().getFileName(), items.getLast().getEndPosition(), items.getLast().getLgfEndPosition(), items.getLast().getId())).get(60, TimeUnit.SECONDS);

        EventLogPosition position = storage.readEventLogPositionAsync().get(READ_TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNotNull(position, "Position should be saved after failover");
    }

    @Test
    void shouldHandleAllNodesUnavailable() {
        List<OpenSearchNode> nodes = List.of(
                new OpenSearchNode("http://localhost:19998", AuthenticationType.NONE, null, null, null, null),
                new OpenSearchNode("http://localhost:19999", AuthenticationType.NONE, null, null, null, null)
        );

        Exception ex = assertThrows(Exception.class, () -> {
            storage = createStorageWithNodes(nodes, Duration.ofSeconds(2));
            storage.writeEventLogDataAsync(createTestItems(1)).get(60, TimeUnit.SECONDS);
        });

        Throwable cause = ex instanceof ExecutionException ? ex.getCause() : ex;
        assertInstanceOf(OpenSearchStorageException.class, cause,
                "Should throw OpenSearchStorageException when all nodes are unavailable, got: " + cause.getClass());
        // GitLab #122: connecting is part of each write attempt, so the write fails once its attempts run out,
        // with the connection failure as the cause.
        assertNotNull(cause.getCause(), "Exception should carry the connection failure as its cause");
        assertTrue(cause.getCause().getMessage().contains("Failed to connect"),
                "Exception cause should mention connection failure, got: " + cause.getCause());
    }

    @Test
    void shouldHandleNonExistentCursorGracefully() throws Exception {
        String testCursorIndex = ".cursor-" + UUID.randomUUID().toString().substring(0, 8);

        OpenSearchStorageSettings settings = createSettings();
        settings.setCursorIndex(testCursorIndex);
        storage = new OpenSearchStorage(settings, NOPLogger.NOP_LOGGER);

        EventLogPosition position = storage.readEventLogPositionAsync().get(READ_TIMEOUT_SEC, TimeUnit.SECONDS);
        assertNull(position, "Position should be null for non-existent cursor");

        assertDoesNotThrow(() -> storage.readEventLogPositionAsync().get(READ_TIMEOUT_SEC, TimeUnit.SECONDS),
                "Reading non-existent cursor should not throw");
    }

    @Test
    void shouldOverwriteCursorOnSubsequentWrites() throws Exception {
        storage = createStorage();

        List<EventLogItem> firstBatch = List.of(
                TestDataGenerator.builder()
                        .id(1)
                        .fileName("first.lgp")
                        .endPosition(100)
                        .dateTime(BASE_DATE_TIME)
                        .build()
        );
        storage.writeEventLogDataAsync(firstBatch).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        List<EventLogItem> secondBatch = List.of(
                TestDataGenerator.builder()
                        .id(2)
                        .fileName("second.lgp")
                        .endPosition(200)
                        .dateTime(BASE_DATE_TIME.plusMinutes(1))
                        .build()
        );
        storage.writeEventLogDataAsync(secondBatch).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
        storage.saveEventLogPositionAsync(new EventLogPosition(secondBatch.getLast().getFileName(), secondBatch.getLast().getEndPosition(), secondBatch.getLast().getLgfEndPosition(), secondBatch.getLast().getId())).get(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS);

        EventLogPosition position = storage.readEventLogPositionAsync().get(READ_TIMEOUT_SEC, TimeUnit.SECONDS);

        assertNotNull(position);
        assertEquals("second.lgp", position.getFileName());
        assertEquals(200, position.getEndPosition());
        assertEquals(2L, position.getId());
    }

    // === Helper methods ===

    private OpenSearchStorage createStorage() {
        return createStorage("M");
    }

    private OpenSearchStorage createStorage(String separation) {
        OpenSearchStorageSettings settings = createSettings();
        settings.setSeparation(separation);
        return new OpenSearchStorage(settings, NOPLogger.NOP_LOGGER);
    }

    private OpenSearchStorageSettings createSettings() {
        OpenSearchStorageSettings settings = new OpenSearchStorageSettings();
        String testIndex = "integration-test-" + UUID.randomUUID().toString().substring(0, 8);
        settings.getNodes().add(new OpenSearchNode(
                getOpenSearchUrl(),
                AuthenticationType.NONE,
                null, null, null, null
        ));
        settings.setIndex(testIndex);
        // Own cursor document per test: the class-wide default (.event-log-cursors/current_position)
        // was shared by every test, and the ones saving id 2 after another saved id 10 only passed
        // while the cursor could roll backwards (GitLab #50). Production isolates the same way, by
        // the per-exporter storageQualifier.
        settings.setCursorIndex(".cursor-" + UUID.randomUUID().toString().substring(0, 8));
        settings.setSeparation("M");
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        return settings;
    }

    private OpenSearchStorage createStorageWithNodes(List<OpenSearchNode> nodes, Duration maxRetryTimeout) {
        OpenSearchStorageSettings settings = new OpenSearchStorageSettings();
        String testIndex = "integration-test-" + UUID.randomUUID().toString().substring(0, 8);
        settings.getNodes().addAll(nodes);
        settings.setIndex(testIndex);
        settings.setSeparation("M");
        settings.setMaximumRetries(1);
        settings.setMaxRetryTimeout(maxRetryTimeout);
        return new OpenSearchStorage(settings, NOPLogger.NOP_LOGGER);
    }

    private List<EventLogItem> createTestItems(int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> TestDataGenerator.builder()
                        .id(i + 1)
                        .fileName("test_" + (i + 1) + ".lgp")
                        .endPosition(i * 100 + 100)
                        .dateTime(BASE_DATE_TIME.plusMinutes(i))
                        .event("TestEvent_" + (i + 1))
                        .build())
                .toList();
    }
}
