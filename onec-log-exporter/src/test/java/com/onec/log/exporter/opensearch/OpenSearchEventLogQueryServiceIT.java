package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.AbstractOpenSearchE2ETest;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class OpenSearchEventLogQueryServiceIT extends AbstractOpenSearchE2ETest {

    private static final int ASYNC_TIMEOUT_SECONDS = 30;

    private OpenSearchStorage storage;
    private OpenSearchEventLogQueryService queryService;
    private String testIndex;

    @BeforeEach
    void setUp() {
        testIndex = "query-test-" + UUID.randomUUID().toString().substring(0, 8);
        OpenSearchStorageSettings settings = createSettings(testIndex);

        storage = new OpenSearchStorage(settings, NOPLogger.NOP_LOGGER);
        queryService = new OpenSearchEventLogQueryService(settings, null);
    }

    @AfterEach
    void tearDown() {
        if (queryService != null) {
            queryService.close();
        }
        if (storage != null) {
            storage.close();
        }
    }

    @Test
    void roundTrip_writeAndSearch() throws Exception {
        List<EventLogItem> items = createItemsWithSequentialDates(5, LocalDateTime.of(2024, 6, 15, 10, 0));

        storage.writeEventLogDataAsync(items).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults())
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(5, result.totalCount());
        assertEquals(5, result.items().size());
    }

    @Test
    void searchByEvent() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1).fileName("test_1.lgp").endPosition(1)
                        .dateTime(baseTime.plusMinutes(1))
                        .event("_$Data$_.Update").build(),
                TestDataGenerator.builder()
                        .id(2).fileName("test_2.lgp").endPosition(2)
                        .dateTime(baseTime.plusMinutes(2))
                        .event("_$Data$_.Update").build(),
                TestDataGenerator.builder()
                        .id(3).fileName("test_3.lgp").endPosition(3)
                        .dateTime(baseTime.plusMinutes(3))
                        .event("_$Session$_.Start").build(),
                TestDataGenerator.builder()
                        .id(4).fileName("test_4.lgp").endPosition(4)
                        .dateTime(baseTime.plusMinutes(4))
                        .event("_$Session$_.Start").build(),
                TestDataGenerator.builder()
                        .id(5).fileName("test_5.lgp").endPosition(5)
                        .dateTime(baseTime.plusMinutes(5))
                        .event("_$Session$_.End").build()
        );

        storage.writeEventLogDataAsync(items).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .event("_$Data$_.Update")
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria)
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(2, result.totalCount());
        assertEquals(2, result.items().size());
        assertTrue(result.items().stream().allMatch(i -> "_$Data$_.Update".equals(i.getEvent())));
    }

    @Test
    void searchByUser() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1).fileName("test_1.lgp").endPosition(1)
                        .dateTime(baseTime.plusMinutes(1))
                        .user("Admin").event("Event1").build(),
                TestDataGenerator.builder()
                        .id(2).fileName("test_2.lgp").endPosition(2)
                        .dateTime(baseTime.plusMinutes(2))
                        .user("Admin").event("Event2").build(),
                TestDataGenerator.builder()
                        .id(3).fileName("test_3.lgp").endPosition(3)
                        .dateTime(baseTime.plusMinutes(3))
                        .user("Operator").event("Event3").build(),
                TestDataGenerator.builder()
                        .id(4).fileName("test_4.lgp").endPosition(4)
                        .dateTime(baseTime.plusMinutes(4))
                        .user("Operator").event("Event4").build(),
                TestDataGenerator.builder()
                        .id(5).fileName("test_5.lgp").endPosition(5)
                        .dateTime(baseTime.plusMinutes(5))
                        .user("Guest").event("Event5").build()
        );

        storage.writeEventLogDataAsync(items).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .user("Admin")
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria)
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(2, result.totalCount());
        assertEquals(2, result.items().size());
        assertTrue(result.items().stream().allMatch(i -> "Admin".equals(i.getUser())));
    }

    @Test
    void searchByComment() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1).fileName("test_1.lgp").endPosition(1)
                        .dateTime(baseTime.plusMinutes(1))
                        .comment("important task completed").event("Event1").build(),
                TestDataGenerator.builder()
                        .id(2).fileName("test_2.lgp").endPosition(2)
                        .dateTime(baseTime.plusMinutes(2))
                        .comment("important task started").event("Event2").build(),
                TestDataGenerator.builder()
                        .id(3).fileName("test_3.lgp").endPosition(3)
                        .dateTime(baseTime.plusMinutes(3))
                        .comment("regular operation").event("Event3").build()
        );

        storage.writeEventLogDataAsync(items).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .comment("important task")
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria)
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(2, result.totalCount());
        assertEquals(2, result.items().size());
        assertTrue(result.items().stream()
                .allMatch(i -> i.getComment() != null && i.getComment().contains("important task")));
    }

    @Test
    void pagination() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);
        List<EventLogItem> items = createItemsWithSequentialDates(10, baseTime);

        storage.writeEventLogDataAsync(items).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .offset(2)
                .limit(3)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria)
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(10, result.totalCount());
        assertEquals(3, result.items().size());
        assertEquals(2, result.offset());
        assertEquals(3, result.limit());
        assertTrue(result.hasMore());
    }

    @Test
    void countEvents() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);
        List<EventLogItem> items = createItemsWithSequentialDates(7, baseTime);

        storage.writeEventLogDataAsync(items).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        Long count = queryService.countEvents(EventLogSearchCriteria.defaults())
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(7L, count);
    }

    @Test
    void countEventsWithFilter() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1).fileName("test_1.lgp").endPosition(1)
                        .dateTime(baseTime.plusMinutes(1))
                        .event("_$Data$_.Update").computer("Server01").build(),
                TestDataGenerator.builder()
                        .id(2).fileName("test_2.lgp").endPosition(2)
                        .dateTime(baseTime.plusMinutes(2))
                        .event("_$Data$_.Update").computer("Server01").build(),
                TestDataGenerator.builder()
                        .id(3).fileName("test_3.lgp").endPosition(3)
                        .dateTime(baseTime.plusMinutes(3))
                        .event("_$Session$_.Start").computer("Server02").build(),
                TestDataGenerator.builder()
                        .id(4).fileName("test_4.lgp").endPosition(4)
                        .dateTime(baseTime.plusMinutes(4))
                        .event("_$Session$_.Start").computer("Server02").build(),
                TestDataGenerator.builder()
                        .id(5).fileName("test_5.lgp").endPosition(5)
                        .dateTime(baseTime.plusMinutes(5))
                        .event("_$Session$_.End").computer("Server03").build()
        );

        storage.writeEventLogDataAsync(items).get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .event("_$Data$_.Update")
                .build();

        Long count = queryService.countEvents(criteria)
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(2L, count);
    }

    @Test
    void emptyResult() throws Exception {
        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults())
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertEquals(0, result.totalCount());
        assertTrue(result.items().isEmpty());
    }

    // --- Helper methods ---

    private OpenSearchStorageSettings createSettings(String indexName) {
        OpenSearchNode node = new OpenSearchNode(
                getOpenSearchUrl(),
                AuthenticationType.NONE,
                null, null, null, null);

        OpenSearchStorageSettings settings = new OpenSearchStorageSettings();
        settings.getNodes().add(node);
        settings.setIndex(indexName);
        settings.setSeparation("M");
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        return settings;
    }

    private List<EventLogItem> createItemsWithSequentialDates(int count, LocalDateTime baseTime) {
        List<EventLogItem> items = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            items.add(TestDataGenerator.builder()
                    .id(i + 1)
                    .fileName("test_" + (i + 1) + ".lgp")
                    .endPosition(i + 1)
                    .dateTime(baseTime.plusMinutes(i + 1))
                    .event("Event_" + (i + 1))
                    .build());
        }
        return items;
    }

    private void refreshIndex(String indexPattern) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder()
                    .uri(URI.create(getOpenSearchUrl() + "/" + indexPattern + "/_refresh"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            client.send(request, HttpResponse.BodyHandlers.discarding());
        }
    }
}
