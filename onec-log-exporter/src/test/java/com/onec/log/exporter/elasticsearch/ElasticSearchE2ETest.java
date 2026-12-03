package com.onec.log.exporter.elasticsearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.AbstractElasticsearchE2ETest;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ElasticSearchE2ETest extends AbstractElasticsearchE2ETest {

    private static final int WRITE_TIMEOUT_SEC = 30;
    private static final int READ_TIMEOUT_SEC = 10;
    private static final LocalDateTime BASE_DATE_TIME = TestDataGenerator.DEFAULT_DATE_TIME;

    private ElasticSearchStorage storage;

    @BeforeEach
    void setUp() {
        assertTrue(elasticsearchContainer.isRunning(), "Elasticsearch container should be running");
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
    void shouldHandleNonExistentCursorGracefully() throws Exception {
        String testCursorIndex = ".cursor-" + UUID.randomUUID().toString().substring(0, 8);

        ElasticSearchStorageSettings settings = createSettings();
        settings.setCursorIndex(testCursorIndex);
        storage = new ElasticSearchStorage(settings, NOPLogger.NOP_LOGGER);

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

    private ElasticSearchStorage createStorage() {
        return createStorage("M");
    }

    private ElasticSearchStorage createStorage(String separation) {
        ElasticSearchStorageSettings settings = createSettings();
        settings.setSeparation(separation);
        return new ElasticSearchStorage(settings, NOPLogger.NOP_LOGGER);
    }

    private ElasticSearchStorageSettings createSettings() {
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        String testIndex = "integration-test-" + UUID.randomUUID().toString().substring(0, 8);
        settings.getNodes().add(new ElasticSearchNode(
                getElasticsearchUrl(),
                AuthenticationType.BASIC,
                null, null,
                ELASTICSEARCH_TEST_USERNAME,
                ELASTICSEARCH_TEST_PASSWORD,
                false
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
