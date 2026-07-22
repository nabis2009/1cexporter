package com.onec.log.exporter.clickhouse;

import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.core.query.SortField;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class ClickHouseEventLogQueryServiceIT {

    private static final int CLICKHOUSE_PORT = 8123;
    private static final String DB_USER = "default";
    private static final String DB_PASSWORD = "test";

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> clickHouseContainer = new GenericContainer<>(TestContainerImages.clickhouse())
            .withExposedPorts(CLICKHOUSE_PORT, 9000)
            .withEnv("CLICKHOUSE_DB", "default")
            .withEnv("CLICKHOUSE_USER", DB_USER)
            .withEnv("CLICKHOUSE_PASSWORD", DB_PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .waitingFor(Wait.forHttp("/ping").forPort(CLICKHOUSE_PORT).forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(60)));

    private static ClickHouseStorage storage;
    private static ClickHouseEventLogQueryService queryService;
    private static ExecutorService executorService;

    @BeforeAll
    static void setUp() {
        String connectionUrl = buildConnectionUrl();
        executorService = Executors.newVirtualThreadPerTaskExecutor();

        storage = ClickHouseStorage.builder(connectionUrl)
                .maxConcurrentWrites(10)
                .executorService(executorService)
                .build();

        List<EventLogItem> testData = List.of(
                TestDataGenerator.builder()
                        .id(1L).fileName("test.lgp").endPosition(100L).lgfEndPosition(200L)
                        .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                        .severity(Severity.ERROR)
                        .transactionStatus(TransactionStatus.COMMITTED)
                        .user("Admin").computer("SERVER01").application("1CV8")
                        .event("_$Data$_.Update").metadata("Catalog.Products")
                        .comment("important update operation")
                        .data("<xml>test data content</xml>")
                        .session(1001L)
                        .build(),
                TestDataGenerator.builder()
                        .id(2L).fileName("test.lgp").endPosition(200L).lgfEndPosition(300L)
                        .dateTime(LocalDateTime.of(2024, 1, 15, 11, 0, 0))
                        .severity(Severity.INFORMATION)
                        .transactionStatus(TransactionStatus.COMMITTED)
                        .user("User1").computer("WORKSTATION01").application("1CV8C")
                        .event("_$Session$_.Start").metadata("InformationRegister.Config")
                        .comment("session started")
                        .data("<xml>session info</xml>")
                        .session(1002L)
                        .build(),
                TestDataGenerator.builder()
                        .id(3L).fileName("test.lgp").endPosition(300L).lgfEndPosition(400L)
                        .dateTime(LocalDateTime.of(2024, 1, 15, 12, 0, 0))
                        .severity(Severity.WARNING)
                        .transactionStatus(TransactionStatus.ROLLED_BACK)
                        .user("Admin").computer("SERVER01").application("1CV8")
                        .event("_$Data$_.Delete").metadata("Catalog.Products")
                        .comment("rollback after delete")
                        .data("<xml>delete details</xml>")
                        .session(1003L)
                        .build(),
                TestDataGenerator.builder()
                        .id(4L).fileName("test.lgp").endPosition(400L).lgfEndPosition(500L)
                        .dateTime(LocalDateTime.of(2024, 1, 16, 9, 0, 0))
                        .severity(Severity.ERROR)
                        .transactionStatus(TransactionStatus.NONE)
                        .user("System").computer("SERVER02").application("BackgroundJob")
                        .event("_$Data$_.Post").metadata("Document.Invoice")
                        .comment("posting failed with error")
                        .data("<xml>error details</xml>")
                        .session(1004L)
                        .build(),
                TestDataGenerator.builder()
                        .id(5L).fileName("test.lgp").endPosition(500L).lgfEndPosition(600L)
                        .dateTime(LocalDateTime.of(2024, 1, 16, 10, 0, 0))
                        .severity(Severity.INFORMATION)
                        .transactionStatus(TransactionStatus.COMMITTED)
                        .user("Admin").computer("SERVER01").application("1CV8")
                        .event("_$InfoBase$_.ConfigUpdate").metadata("InformationRegister.Config")
                        .comment("configuration updated successfully")
                        .data("<xml>config update</xml>")
                        .session(1005L)
                        .build()
        );

        storage.writeEventLogDataAsync(testData).join();

        ClickHouseClient queryClient = new ClickHouseClient(connectionUrl);
        CircuitBreaker circuitBreaker = CircuitBreaker.builder("test-query")
                .failureThreshold(5)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedCallsInHalfOpen(2)
                .build();

        queryService = new ClickHouseEventLogQueryService(queryClient, circuitBreaker, executorService, null);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (queryService != null) {
            queryService.close();
        }
        if (storage != null) {
            storage.close();
        }
        if (executorService != null) {
            executorService.close();
        }
    }

    @Test
    void searchEvents_bySeverity_shouldReturnMatchingItems() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .severity(Severity.ERROR)
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(2, result.totalCount());
        assertEquals(2, result.items().size());
        assertTrue(result.items().stream().allMatch(i -> i.getSeverity() == Severity.ERROR));
    }

    @Test
    void searchEvents_byUser_shouldReturnMatchingItems() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .user("Admin")
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(3, result.totalCount());
        assertTrue(result.items().stream().allMatch(i -> "Admin".equals(i.getUser())));
    }

    @Test
    void searchEvents_byDateTimeRange_shouldReturnMatchingItems() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .dateTimeFrom(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                .dateTimeTo(LocalDateTime.of(2024, 1, 15, 12, 0, 0))
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(3, result.totalCount());
        assertTrue(result.items().stream()
                .allMatch(i -> !i.getDateTime().isBefore(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                        && !i.getDateTime().isAfter(LocalDateTime.of(2024, 1, 15, 12, 0, 0))));
    }

    @Test
    void searchEvents_withPagination_shouldRespectOffsetAndLimit() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .offset(0)
                .limit(2)
                .sortField(SortField.DATE_TIME)
                .sortAscending(true)
                .build();

        EventLogSearchResult firstPage = queryService.searchEvents(criteria).join();

        assertEquals(5, firstPage.totalCount());
        assertEquals(2, firstPage.items().size());
        assertTrue(firstPage.hasMore());

        EventLogSearchCriteria secondPageCriteria = EventLogSearchCriteria.builder()
                .offset(2)
                .limit(2)
                .sortField(SortField.DATE_TIME)
                .sortAscending(true)
                .build();

        EventLogSearchResult secondPage = queryService.searchEvents(secondPageCriteria).join();

        assertEquals(5, secondPage.totalCount());
        assertEquals(2, secondPage.items().size());
        assertTrue(secondPage.hasMore());

        EventLogSearchCriteria thirdPageCriteria = EventLogSearchCriteria.builder()
                .offset(4)
                .limit(2)
                .sortField(SortField.DATE_TIME)
                .sortAscending(true)
                .build();

        EventLogSearchResult thirdPage = queryService.searchEvents(thirdPageCriteria).join();

        assertEquals(5, thirdPage.totalCount());
        assertEquals(1, thirdPage.items().size());
        assertFalse(thirdPage.hasMore());
    }

    @Test
    void searchEvents_withSortAscending_shouldReturnItemsInOrder() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .sortField(SortField.DATE_TIME)
                .sortAscending(true)
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(5, result.items().size());
        for (int i = 1; i < result.items().size(); i++) {
            LocalDateTime prev = result.items().get(i - 1).getDateTime();
            LocalDateTime curr = result.items().get(i).getDateTime();
            assertTrue(prev.compareTo(curr) <= 0,
                    "Items should be sorted ascending by DateTime: " + prev + " <= " + curr);
        }
    }

    @Test
    void searchEvents_withSortDescending_shouldReturnItemsInReverseOrder() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .sortField(SortField.DATE_TIME)
                .sortAscending(false)
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(5, result.items().size());
        for (int i = 1; i < result.items().size(); i++) {
            LocalDateTime prev = result.items().get(i - 1).getDateTime();
            LocalDateTime curr = result.items().get(i).getDateTime();
            assertTrue(prev.compareTo(curr) >= 0,
                    "Items should be sorted descending by DateTime: " + prev + " >= " + curr);
        }
    }

    @Test
    void countEvents_shouldReturnTotalCount() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        Long count = queryService.countEvents(criteria).join();

        assertEquals(5L, count);
    }

    @Test
    void countEvents_withFilter_shouldReturnFilteredCount() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .severity(Severity.WARNING)
                .build();

        Long count = queryService.countEvents(criteria).join();

        assertEquals(1L, count);
    }

    @Test
    void searchEvents_byCommentSubstring_shouldReturnMatchingItems() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .comment("update")
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertTrue(result.totalCount() >= 2);
        assertTrue(result.items().stream()
                .allMatch(i -> i.getComment() != null && i.getComment().toLowerCase().contains("update")));
    }

    @Test
    void searchEvents_byDataSubstring_shouldReturnMatchingItems() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .data("error details")
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(1, result.totalCount());
        assertTrue(result.items().getFirst().getData().contains("error details"));
    }

    @Test
    void searchEvents_withMultipleFilters_shouldCombineWithAnd() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .severity(Severity.ERROR)
                .user("Admin")
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(1, result.totalCount());
        var item = result.items().getFirst();
        assertEquals(Severity.ERROR, item.getSeverity());
        assertEquals("Admin", item.getUser());
    }

    @Test
    void searchEvents_withNoMatchingFilter_shouldReturnEmptyResult() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .user("NonExistentUser")
                .limit(100)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(0, result.totalCount());
        assertTrue(result.items().isEmpty());
    }

    private static String buildConnectionUrl() {
        String host = clickHouseContainer.getHost();
        Integer port = clickHouseContainer.getMappedPort(CLICKHOUSE_PORT);
        return String.format("jdbc:clickhouse://%s:%d/default?user=%s&password=%s", host, port, DB_USER, DB_PASSWORD);
    }
}
