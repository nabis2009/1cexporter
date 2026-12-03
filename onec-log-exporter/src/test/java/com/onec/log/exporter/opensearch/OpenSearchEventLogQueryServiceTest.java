package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.core.query.SortField;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch._types.ShardStatistics;
import org.opensearch.client.opensearch._types.SortOrder;
import org.opensearch.client.opensearch._types.query_dsl.BoolQuery;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.CountRequest;
import org.opensearch.client.opensearch.core.CountResponse;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.search.Hit;
import org.opensearch.client.opensearch.core.search.HitsMetadata;
import org.opensearch.client.opensearch.core.search.TotalHits;
import org.opensearch.client.opensearch.core.search.TotalHitsRelation;
import org.opensearch.client.transport.OpenSearchTransport;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.tripOpen;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class OpenSearchEventLogQueryServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OpenSearchStorageSettings settings;
    private CircuitBreaker circuitBreaker;
    private OpenSearchAsyncClient mockClient;
    private OpenSearchTransport mockTransport;
    private OpenSearchEventLogQueryService queryService;

    @BeforeEach
    void setUp() {
        settings = new OpenSearchStorageSettings();
        settings.setIndex("test-index");
        settings.setSeparation("H");
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));

        OpenSearchNode node = new OpenSearchNode();
        node.setHost("http://localhost:9200");
        node.setAuthenticationType(AuthenticationType.NONE);
        settings.getNodes().add(node);

        circuitBreaker = CircuitBreaker.builder("os-query-test")
                .failureThreshold(5)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedCallsInHalfOpen(2)
                .build();

        mockClient = mock(OpenSearchAsyncClient.class);
        mockTransport = mock(OpenSearchTransport.class);

        queryService = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, null, mockClient, mockTransport);
    }

    @AfterEach
    void tearDown() {
        if (queryService != null) {
            queryService.close();
        }
    }

    // --- searchEvents tests ---

    @Test
    void searchEvents_withFullCriteria_shouldReturnResult() throws IOException {
        ObjectNode source = createFullEventNode();
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(source), 1L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .severity(Severity.ERROR)
                .transactionStatus(TransactionStatus.COMMITTED)
                .user("admin")
                .computer("SERVER01")
                .application("1CV8")
                .event("_$Data$_.Update")
                .metadata("Catalog.Products")
                .session(12345L)
                .comment("important")
                .data("test data")
                .dateTimeFrom(LocalDateTime.of(2024, 1, 1, 0, 0))
                .dateTimeTo(LocalDateTime.of(2024, 12, 31, 23, 59))
                .offset(0)
                .limit(50)
                .sortField(SortField.DATE_TIME)
                .sortAscending(false)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertNotNull(result);
        assertEquals(1, result.items().size());
        assertEquals(1L, result.totalCount());
        assertEquals(0, result.offset());
        assertEquals(50, result.limit());
    }

    @Test
    void searchEvents_withEmptyCriteria_shouldReturnEmptyResult() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertNotNull(result);
        assertTrue(result.items().isEmpty());
        assertEquals(0, result.totalCount());
    }

    @Test
    void searchEvents_withNullCriteria_shouldThrowNpe() {
        assertThrows(NullPointerException.class, () -> queryService.searchEvents(null));
    }

    @Test
    void searchEvents_shouldPassPagination() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .offset(100)
                .limit(25)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertNotNull(result);
        assertEquals(100, result.offset());
        assertEquals(25, result.limit());

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        SearchRequest captured = captor.getValue();
        assertEquals(100, captured.from());
        assertEquals(25, captured.size());
    }

    @Test
    void searchEvents_defaultSortOrder_shouldOrderByDateTimeDesc() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        SearchRequest captured = captor.getValue();
        assertFalse(captured.sort().isEmpty());
        assertEquals("dateTime", captured.sort().getFirst().field().field());
        assertEquals(SortOrder.Desc, captured.sort().getFirst().field().order());
    }

    @ParameterizedTest
    @EnumSource(SortField.class)
    void searchEvents_shouldMapAllSortFields(SortField sortField) throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .sortField(sortField)
                .sortAscending(true)
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        SearchRequest captured = captor.getValue();
        assertFalse(captured.sort().isEmpty());

        String expectedField = switch (sortField) {
            case DATE_TIME -> "dateTime";
            case SEVERITY -> "severity";
            case USER -> "user";
            case COMPUTER -> "computer";
            case APPLICATION -> "application";
            case EVENT -> "event";
            case SESSION -> "session";
            case METADATA -> "metadata";
            case CONNECTION -> "connection";
            case SERVER -> "server";
        };

        assertEquals(expectedField, captured.sort().getFirst().field().field(),
                "Sort field mapping for " + sortField);
        assertEquals(SortOrder.Asc, captured.sort().getFirst().field().order());
    }

    @Test
    void searchEvents_withSeverityFilter_shouldBuildTermsQueryWithBothVariants() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .severity(Severity.WARNING)
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        Query capturedQuery = captor.getValue().query();
        assertNotNull(capturedQuery);
        BoolQuery boolQuery = capturedQuery.bool();
        assertNotNull(boolQuery);
        assertFalse(boolQuery.filter().isEmpty());

        Query severityQuery = boolQuery.filter().stream()
                .filter(q -> q.isTerms() && "severity".equals(q.terms().field()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Should contain terms query for severity"));

        List<String> termValues = severityQuery.terms().terms().value().stream()
                .map(org.opensearch.client.opensearch._types.FieldValue::stringValue)
                .toList();
        assertTrue(termValues.contains("Предупреждение"), "Should contain display value 'Предупреждение'");
        assertTrue(termValues.contains("WARNING"), "Should contain enum name 'WARNING'");
    }

    @Test
    void searchEvents_withCommentFilter_shouldBuildMatchPhraseQuery() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .comment("search term")
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        Query capturedQuery = captor.getValue().query();
        assertNotNull(capturedQuery);
        BoolQuery boolQuery = capturedQuery.bool();
        assertNotNull(boolQuery);

        boolean hasCommentMatchPhrase = boolQuery.filter().stream()
                .anyMatch(q -> q.isMatchPhrase() && "comment".equals(q.matchPhrase().field()));
        assertTrue(hasCommentMatchPhrase, "Should contain match_phrase query for comment");
    }

    @Test
    void searchEvents_withDataFilter_shouldBuildMatchPhraseQuery() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .data("xml content")
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        Query capturedQuery = captor.getValue().query();
        assertNotNull(capturedQuery);
        BoolQuery boolQuery = capturedQuery.bool();
        assertNotNull(boolQuery);

        boolean hasDataMatchPhrase = boolQuery.filter().stream()
                .anyMatch(q -> q.isMatchPhrase() && "data".equals(q.matchPhrase().field()));
        assertTrue(hasDataMatchPhrase, "Should contain match_phrase query for data");
    }

    @Test
    void searchEvents_withDateRangeFilter_shouldBuildRangeQueries() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .dateTimeFrom(LocalDateTime.of(2024, 1, 1, 0, 0))
                .dateTimeTo(LocalDateTime.of(2024, 12, 31, 23, 59))
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        Query capturedQuery = captor.getValue().query();
        assertNotNull(capturedQuery);
        BoolQuery boolQuery = capturedQuery.bool();
        assertNotNull(boolQuery);

        long rangeQueryCount = boolQuery.filter().stream()
                .filter(Query::isRange)
                .count();
        assertEquals(2, rangeQueryCount, "Should have 2 range queries (from and to)");
    }

    @Test
    void searchEvents_withSessionFilter_shouldBuildNumericTermQuery() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .session(12345L)
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        Query capturedQuery = captor.getValue().query();
        assertNotNull(capturedQuery);
        BoolQuery boolQuery = capturedQuery.bool();
        assertNotNull(boolQuery);

        boolean hasSessionTerm = boolQuery.filter().stream()
                .anyMatch(q -> q.isTerm() && "session".equals(q.term().field()));
        assertTrue(hasSessionTerm, "Should contain term query for session");
    }

    @Test
    void searchEvents_withKeywordFilters_shouldBuildTermQueries() throws IOException {
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .user("admin")
                .computer("SERVER01")
                .application("1CV8")
                .event("_$Data$_.Update")
                .metadata("Catalog.Products")
                .transactionStatus(TransactionStatus.COMMITTED)
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        Query capturedQuery = captor.getValue().query();
        assertNotNull(capturedQuery);
        BoolQuery boolQuery = capturedQuery.bool();
        assertNotNull(boolQuery);
        assertEquals(6, boolQuery.filter().size(), "Should have 6 filter queries");

        List<String> termFields = boolQuery.filter().stream()
                .filter(Query::isTerm)
                .map(q -> q.term().field())
                .toList();

        assertTrue(termFields.contains("user"));
        assertTrue(termFields.contains("computer"));
        assertTrue(termFields.contains("application"));
        assertTrue(termFields.contains("event"));
        assertTrue(termFields.contains("metadata"));

        boolean hasTransactionStatusTerms = boolQuery.filter().stream()
                .anyMatch(q -> q.isTerms() && "transactionStatus".equals(q.terms().field()));
        assertTrue(hasTransactionStatusTerms, "Should contain terms query for transactionStatus");
    }

    // --- countEvents tests ---

    @Test
    void countEvents_shouldReturnCorrectCount() throws IOException {
        CountResponse countResponse = CountResponse.of(c -> c
                .count(42)
                .shards(sh -> sh.total(1).successful(1).failed(0)));
        when(mockClient.count(any(CountRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(countResponse));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        Long count = queryService.countEvents(criteria).join();

        assertEquals(42L, count);
    }

    @Test
    void countEvents_withFilters_shouldPassQueryToOpenSearch() throws IOException {
        CountResponse countResponse = CountResponse.of(c -> c
                .count(10)
                .shards(sh -> sh.total(1).successful(1).failed(0)));
        when(mockClient.count(any(CountRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(countResponse));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .severity(Severity.ERROR)
                .user("admin")
                .build();

        Long count = queryService.countEvents(criteria).join();

        assertEquals(10L, count);

        ArgumentCaptor<CountRequest> captor = ArgumentCaptor.forClass(CountRequest.class);
        verify(mockClient).count(captor.capture());

        Query capturedQuery = captor.getValue().query();
        assertNotNull(capturedQuery);
        BoolQuery boolQuery = capturedQuery.bool();
        assertNotNull(boolQuery);
        assertEquals(2, boolQuery.filter().size());
    }

    @Test
    void countEvents_withNullCriteria_shouldThrowNpe() {
        assertThrows(NullPointerException.class, () -> queryService.countEvents(null));
    }

    // --- CircuitBreaker tests ---

    @Test
    void searchEvents_whenCircuitBreakerOpen_shouldThrowStorageUnavailableException() {
        tripOpen(circuitBreaker);
        assertEquals(CircuitBreaker.State.OPEN, circuitBreaker.getState());

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        var future = queryService.searchEvents(criteria);
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(StorageUnavailableException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("temporarily unavailable"));
    }

    @Test
    void countEvents_whenCircuitBreakerOpen_shouldThrowStorageUnavailableException() {
        tripOpen(circuitBreaker);
        assertEquals(CircuitBreaker.State.OPEN, circuitBreaker.getState());

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        var future = queryService.countEvents(criteria);
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(StorageUnavailableException.class, ex.getCause());
    }

    @Test
    void searchEvents_whenClientThrows_shouldWrapException() throws IOException {
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("OS connection failed")));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        var future = queryService.searchEvents(criteria);
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(OpenSearchStorageException.class, ex.getCause());
    }

    @Test
    void countEvents_whenClientThrows_shouldWrapException() throws IOException {
        when(mockClient.count(any(CountRequest.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("OS connection failed")));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        var future = queryService.countEvents(criteria);
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(OpenSearchStorageException.class, ex.getCause());
    }

    // --- Index pattern tests ---

    @ParameterizedTest
    @ValueSource(strings = {"H", "D", "M"})
    void searchEvents_withRotationSeparation_shouldUseWildcardPattern(String separation) throws IOException {
        settings.setSeparation(separation);
        queryService.close();
        queryService = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, null, mockClient, mockTransport);

        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        queryService.searchEvents(EventLogSearchCriteria.defaults()).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        String indexPattern = captor.getValue().index().getFirst();
        assertTrue(indexPattern.endsWith("-*"),
                "Separation '" + separation + "' should produce wildcard pattern, got: " + indexPattern);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"X", "invalid", "  "})
    void searchEvents_withNoRotationSeparation_shouldUseAllSuffix(String separation) throws IOException {
        settings.setSeparation(separation);
        queryService.close();
        queryService = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, null, mockClient, mockTransport);

        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        queryService.searchEvents(EventLogSearchCriteria.defaults()).join();

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

        String indexPattern = captor.getValue().index().getFirst();
        assertTrue(indexPattern.endsWith("-all"),
                "Separation '" + separation + "' should produce '-all' suffix, got: " + indexPattern);
    }

    // --- mapHitToEventLogItem tests ---

    @Test
    void searchEvents_shouldMapAllEventLogItemFields() throws IOException {
        ObjectNode source = createFullEventNode();
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(source), 1L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults()).join();

        assertEquals(1, result.items().size());
        EventLogItem item = result.items().getFirst();

        assertEquals("test.lgp", item.getFileName());
        assertEquals(100L, item.getEndPosition());
        assertEquals(200L, item.getLgfEndPosition());
        assertEquals(1L, item.getId());
        assertNotNull(item.getDateTime());
        assertEquals(TransactionStatus.COMMITTED, item.getTransactionStatus());
        assertEquals(42L, item.getTransactionNumber());
        assertEquals("uuid-1", item.getUserUuid());
        assertEquals("Admin", item.getUser());
        assertEquals("SERVER01", item.getComputer());
        assertEquals("1CV8", item.getApplication());
        assertEquals(5L, item.getConnection());
        assertEquals("_$Data$_.Update", item.getEvent());
        assertEquals(Severity.ERROR, item.getSeverity());
        assertEquals("test comment", item.getComment());
        assertEquals("meta-uuid", item.getMetadataUuid());
        assertEquals("Catalog.Products", item.getMetadata());
        assertEquals("<data/>", item.getData());
        assertEquals("presentation", item.getDataPresentation());
        assertEquals("srv", item.getServer());
        assertEquals(1541, item.getMainPort());
        assertEquals(1560, item.getAddPort());
        assertEquals(999L, item.getSession());
    }

    @Test
    void searchEvents_withNullSource_shouldFilterOutNullItems() throws IOException {
        Hit<ObjectNode> hitWithNull = Hit.of(h -> h
                .index("test-index-all")
                .id("1")
                .source(null));
        HitsMetadata<ObjectNode> hitsMetadata = HitsMetadata.of(h -> h
                .total(TotalHits.of(t -> t.value(1).relation(TotalHitsRelation.Eq)))
                .hits(List.of(hitWithNull)));
        SearchResponse<ObjectNode> response = buildSearchResponseRaw(hitsMetadata);

        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults()).join();

        assertEquals(1L, result.totalCount());
        assertTrue(result.items().isEmpty());
    }

    @Test
    void searchEvents_withMissingFields_shouldReturnDefaults() throws IOException {
        ObjectNode source = MAPPER.createObjectNode();
        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(source), 1L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults()).join();

        assertEquals(1, result.items().size());
        EventLogItem item = result.items().getFirst();

        assertEquals("", item.getFileName());
        assertEquals(0L, item.getEndPosition());
        assertEquals(0L, item.getId());
        assertEquals(LocalDateTime.MIN, item.getDateTime());
        assertEquals(TransactionStatus.NONE, item.getTransactionStatus());
        assertEquals(Severity.INFORMATION, item.getSeverity());
        assertNull(item.getUser());
        assertNull(item.getComputer());
        assertEquals(0L, item.getSession());
        assertEquals(0, item.getMainPort());
        assertEquals(0, item.getAddPort());
    }

    @Test
    void searchEvents_withMultipleResults_shouldReturnAllItems() throws IOException {
        ObjectNode source1 = MAPPER.createObjectNode();
        source1.put("user", "User1");
        source1.put("severity", "Ошибка");

        ObjectNode source2 = MAPPER.createObjectNode();
        source2.put("user", "User2");
        source2.put("severity", "Предупреждение");

        ObjectNode source3 = MAPPER.createObjectNode();
        source3.put("user", "User3");
        source3.put("severity", "Информация");

        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(source1, source2, source3), 100L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults()).join();

        assertEquals(3, result.items().size());
        assertEquals(100L, result.totalCount());
        assertTrue(result.hasMore());

        assertEquals("User1", result.items().get(0).getUser());
        assertEquals("User2", result.items().get(1).getUser());
        assertEquals("User3", result.items().get(2).getUser());
    }

    @Test
    void searchEvents_withDateTimeAsIsoString_shouldParse() throws IOException {
        ObjectNode source = MAPPER.createObjectNode();
        source.put("dateTime", "2024-06-15T14:30:00Z");

        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(source), 1L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults()).join();

        EventLogItem item = result.items().getFirst();
        assertEquals(LocalDateTime.of(2024, 6, 15, 14, 30, 0), item.getDateTime());
    }

    @Test
    void searchEvents_withDateTimeAsEpochMillis_shouldParse() throws IOException {
        ObjectNode source = MAPPER.createObjectNode();
        source.put("dateTime", 1718457000000L);

        SearchResponse<ObjectNode> response = buildSearchResponse(List.of(source), 1L);
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults()).join();

        EventLogItem item = result.items().getFirst();
        assertNotNull(item.getDateTime());
    }

    // --- Metrics integration tests ---

    @Test
    void searchEvents_shouldRecordQueryMetrics() throws IOException {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        try (var serviceWithMetrics = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, metrics, mockClient, mockTransport)) {

            ObjectNode source = createFullEventNode();
            SearchResponse<ObjectNode> response = buildSearchResponse(List.of(source), 1L);
            when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                    .thenReturn(CompletableFuture.completedFuture(response));

            serviceWithMetrics.searchEvents(EventLogSearchCriteria.defaults()).join();

            Counter queryCounter = registry.find("onec.log.query.executed")
                    .tag("destination", "opensearch").counter();
            assertNotNull(queryCounter);
            assertEquals(1.0, queryCounter.count());

            Timer queryTimer = registry.find("onec.log.query.duration")
                    .tag("destination", "opensearch").timer();
            assertNotNull(queryTimer);
            assertEquals(1, queryTimer.count());
        }
    }

    @Test
    void countEvents_shouldRecordQueryMetrics() throws IOException {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        try (var serviceWithMetrics = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, metrics, mockClient, mockTransport)) {

            CountResponse countResponse = CountResponse.of(c -> c
                    .count(42)
                    .shards(sh -> sh.total(1).successful(1).failed(0)));
            when(mockClient.count(any(CountRequest.class)))
                    .thenReturn(CompletableFuture.completedFuture(countResponse));

            serviceWithMetrics.countEvents(EventLogSearchCriteria.defaults()).join();

            Counter queryCounter = registry.find("onec.log.query.executed")
                    .tag("destination", "opensearch").counter();
            assertNotNull(queryCounter);
            assertEquals(1.0, queryCounter.count());

            Timer queryTimer = registry.find("onec.log.query.duration")
                    .tag("destination", "opensearch").timer();
            assertNotNull(queryTimer);
            assertEquals(1, queryTimer.count());
        }
    }

    @Test
    void searchEvents_onFailure_shouldRecordQueryErrorMetrics() throws IOException {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        try (var serviceWithMetrics = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, metrics, mockClient, mockTransport)) {

            when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("connection refused")));

            var future = serviceWithMetrics.searchEvents(EventLogSearchCriteria.defaults());
            assertThrows(CompletionException.class, future::join);

            Counter errorCounter = registry.find("onec.log.query.errors")
                    .tag("destination", "opensearch").counter();
            assertNotNull(errorCounter);
            assertEquals(1.0, errorCounter.count());
        }
    }

    @Test
    void countEvents_onFailure_shouldRecordQueryErrorMetrics() throws IOException {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        try (var serviceWithMetrics = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, metrics, mockClient, mockTransport)) {

            when(mockClient.count(any(CountRequest.class)))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("connection refused")));

            var future = serviceWithMetrics.countEvents(EventLogSearchCriteria.defaults());
            assertThrows(CompletionException.class, future::join);

            Counter errorCounter = registry.find("onec.log.query.errors")
                    .tag("destination", "opensearch").counter();
            assertNotNull(errorCounter);
            assertEquals(1.0, errorCounter.count());
        }
    }

    @Test
    void searchEvents_whenCircuitBreakerOpen_shouldRecordQueryErrorMetrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        CircuitBreaker openCb = CircuitBreaker.builder("os-metrics-test")
                .failureThreshold(1)
                .waitDurationInOpenState(Duration.ofSeconds(60))
                .permittedCallsInHalfOpen(1)
                .build();
        tripOpen(openCb);

        try (var serviceWithMetrics = new OpenSearchEventLogQueryService(
                settings, openCb, metrics, mockClient, mockTransport)) {

            var future = serviceWithMetrics.searchEvents(EventLogSearchCriteria.defaults());
            assertThrows(CompletionException.class, future::join);

            Counter errorCounter = registry.find("onec.log.query.errors")
                    .tag("destination", "opensearch").counter();
            assertNotNull(errorCounter);
            assertEquals(1.0, errorCounter.count());
        }
    }

    // --- close tests ---

    @Test
    void close_shouldCloseTransport() throws Exception {
        queryService.close();

        verify(mockTransport).close();
    }

    @Test
    void close_calledMultipleTimes_shouldBeIdempotent() throws Exception {
        queryService.close();
        queryService.close();

        verify(mockTransport, times(1)).close();
    }

    @Test
    void connectionError_resetsClientOffClientIoThread() throws Exception {
        CompletableFuture<SearchResponse<ObjectNode>> inFlight = new CompletableFuture<>();
        when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class))).thenReturn(inFlight);

        AtomicReference<Thread> closeThread = new AtomicReference<>();
        CountDownLatch closed = new CountDownLatch(1);
        doAnswer(_ -> {
            closeThread.set(Thread.currentThread());
            closed.countDown();
            return null;
        }).when(mockTransport).close();

        CompletableFuture<EventLogSearchResult> queryFuture =
                queryService.searchEvents(EventLogSearchCriteria.defaults());

        AtomicReference<Thread> ioThread = new AtomicReference<>();
        Thread simulatedIo = Thread.ofPlatform().name("fake-os-io").start(() -> {
            ioThread.set(Thread.currentThread());
            inFlight.completeExceptionally(new ConnectException("Connection refused"));
        });
        simulatedIo.join(5_000);

        assertThrows(CompletionException.class, queryFuture::join);
        assertTrue(closed.await(5, TimeUnit.SECONDS), "клиент должен быть сброшен при сетевой ошибке");
        assertNotNull(closeThread.get());
        assertNotSame(ioThread.get(), closeThread.get(),
                "закрытие клиента не должно идти на его же I/O-потоке (#128)");
    }

    @Test
    void searchEvents_afterClose_shouldThrow() {
        queryService.close();

        var future = queryService.searchEvents(EventLogSearchCriteria.defaults());
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(OpenSearchStorageException.class, ex.getCause());
    }

    @Test
    void countEvents_afterClose_shouldThrow() {
        queryService.close();

        var future = queryService.countEvents(EventLogSearchCriteria.defaults());
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(OpenSearchStorageException.class, ex.getCause());
    }

    // --- Constructor validation tests ---

    @Test
    void constructor_withNullSettings_shouldThrowNpe() {
        assertThrows(NullPointerException.class,
                () -> new OpenSearchEventLogQueryService(null, circuitBreaker, null));
    }

    @Test
    void constructor_withNullCircuitBreaker_shouldThrowNpe() {
        assertThrows(NullPointerException.class,
                () -> new OpenSearchEventLogQueryService(settings, null, null));
    }

    @Test
    void constructor_withEmptyNodes_shouldThrowIllegalArgument() {
        OpenSearchStorageSettings emptySettings = new OpenSearchStorageSettings();
        emptySettings.setIndex("test-index");

        assertThrows(IllegalArgumentException.class,
                () -> new OpenSearchEventLogQueryService(emptySettings, circuitBreaker, null));
    }

    @Test
    void constructor_withEmptyIndex_shouldThrowIllegalArgument() {
        OpenSearchStorageSettings badSettings = new OpenSearchStorageSettings();
        badSettings.setIndex("");
        OpenSearchNode node = new OpenSearchNode();
        node.setHost("http://localhost:9200");
        node.setAuthenticationType(AuthenticationType.NONE);
        badSettings.getNodes().add(node);

        assertThrows(IllegalArgumentException.class,
                () -> new OpenSearchEventLogQueryService(badSettings, circuitBreaker, null));
    }

    @Test
    void constructor_withNullMetrics_shouldNotThrow() {
        try (var service = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, null, mockClient, mockTransport)) {
            assertNotNull(service);
        }
    }

    // --- Index name sanitization ---

    @Test
    void constructor_shouldSanitizeIndexName() throws IOException {
        settings.setIndex("Test Index|Name");
        try (var service = new OpenSearchEventLogQueryService(
                settings, circuitBreaker, null, mockClient, mockTransport)) {

            SearchResponse<ObjectNode> response = buildSearchResponse(List.of(), 0L);
            when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                    .thenReturn(CompletableFuture.completedFuture(response));

            service.searchEvents(EventLogSearchCriteria.defaults()).join();

            ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
            verify(mockClient).search(captor.capture(), eq(ObjectNode.class));

            String indexPattern = captor.getValue().index().getFirst();
            assertFalse(indexPattern.contains(" "), "Index should not contain spaces");
            assertFalse(indexPattern.contains("|"), "Index should not contain pipe");
            assertTrue(indexPattern.startsWith("test"), "Index should be lowercased and sanitized");
        }
    }

    // --- Helper methods ---

    private ObjectNode createFullEventNode() {
        ObjectNode source = MAPPER.createObjectNode();
        source.put("fileName", "test.lgp");
        source.put("endPosition", 100L);
        source.put("lgfEndPosition", 200L);
        source.put("Id", 1L);
        source.put("dateTime", "2024-01-15T10:30:00Z");
        source.put("transactionStatus", "Зафиксирована");
        source.put("transactionDateTime", "2024-01-15T10:29:00Z");
        source.put("transactionNumber", 42L);
        source.put("userUuid", "uuid-1");
        source.put("user", "Admin");
        source.put("computer", "SERVER01");
        source.put("application", "1CV8");
        source.put("connection", 5L);
        source.put("event", "_$Data$_.Update");
        source.put("severity", "Ошибка");
        source.put("comment", "test comment");
        source.put("metadataUuid", "meta-uuid");
        source.put("metadata", "Catalog.Products");
        source.put("data", "<data/>");
        source.put("dataPresentation", "presentation");
        source.put("server", "srv");
        source.put("mainPort", 1541);
        source.put("addPort", 1560);
        source.put("session", 999L);
        return source;
    }

    // --- Outcome of a query (#125) ---

    /** Запрос, путь которого проверяется: у поиска и подсчёта исход записывается каждый в своей цепочке. */
    private enum QueryKind {
        SEARCH("Search"), COUNT("Count");

        /** Начало сообщения о неудаче запроса. */
        final String label;

        QueryKind(String label) {
            this.label = label;
        }
    }

    /**
     * Исход запроса записывается один раз. Прежде удача записывалась до разбора ответа, и неудачный разбор
     * добавлял к ней ещё и неудачу.
     */
    @ParameterizedTest
    @EnumSource(QueryKind.class)
    void query_whenResponseCannotBeRead_recordsOneFailure(QueryKind query) throws IOException {
        var registry = new SimpleMeterRegistry();
        var breaker = CircuitBreaker.builder("os-query-outcome").meterRegistry(registry).build();
        stubUnreadableResponse(query);

        try (var service = new OpenSearchEventLogQueryService(
                settings, breaker, null, mockClient, mockTransport)) {
            var future = run(query, service);
            assertThrows(CompletionException.class, future::join);

            // До закрытия: закрытый сервис снимает метры своего circuit breaker.
            assertEquals(0.0, callsWithOutcome(registry, "success"), "ответ не разобран — удачи нет");
            assertEquals(1.0, callsWithOutcome(registry, "failure"));
        }
    }

    /**
     * Синхронное исключение клиента кончает пробный вызов. Прежде разрешение, взятое до запроса, ничем не
     * возвращалось, и circuit breaker запросов — один на процесс — оставался в HALF_OPEN до рестарта.
     */
    @ParameterizedTest
    @EnumSource(QueryKind.class)
    void query_whenClientThrowsSynchronously_endsTheTrialCall(QueryKind query) throws Exception {
        var breaker = CircuitBreaker.builder("os-query-trial")
                .failureThreshold(1)
                .waitDurationInOpenState(Duration.ofMillis(50))
                .permittedCallsInHalfOpen(1)
                .build();
        tripOpen(breaker);
        Thread.sleep(100); // NOSONAR - testing time-based transition
        stubClientThrows(query, new IllegalStateException("client broke"));

        try (var service = new OpenSearchEventLogQueryService(
                settings, breaker, null, mockClient, mockTransport)) {
            var future = run(query, service);
            assertThrows(CompletionException.class, future::join);
        }

        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(), "проба кончилась учтённой неудачей");
    }

    /** Клиент OpenSearch не запускает запрос и бросает проверяемый IOException — это неудача запроса, как прежде. */
    @ParameterizedTest
    @EnumSource(QueryKind.class)
    void query_whenClientRefusesToStart_failsAsStorageException(QueryKind query) throws IOException {
        var registry = new SimpleMeterRegistry();
        var breaker = CircuitBreaker.builder("os-query-refused").meterRegistry(registry).build();
        var refusal = new IOException("connection reset");
        stubClientThrows(query, refusal);

        try (var service = new OpenSearchEventLogQueryService(
                settings, breaker, null, mockClient, mockTransport)) {
            var future = run(query, service);
            var ex = assertThrows(CompletionException.class, future::join);
            var failure = assertInstanceOf(OpenSearchStorageException.class, ex.getCause());
            assertEquals(query.label + " query failed", failure.getMessage());
            assertSame(refusal, failure.getCause());
            assertEquals(1.0, callsWithOutcome(registry, "failure"));
        }
    }

    /** Ответ приходит, но разобрать его нельзя. */
    @SuppressWarnings("unchecked")
    private void stubUnreadableResponse(QueryKind query) throws IOException {
        var unreadable = new IllegalStateException("unreadable response");
        switch (query) {
            case SEARCH -> {
                SearchResponse<ObjectNode> response = mock(SearchResponse.class);
                when(response.hits()).thenThrow(unreadable);
                when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class)))
                        .thenReturn(CompletableFuture.completedFuture(response));
            }
            case COUNT -> {
                CountResponse response = mock(CountResponse.class);
                when(response.count()).thenThrow(unreadable);
                when(mockClient.count(any(CountRequest.class)))
                        .thenReturn(CompletableFuture.completedFuture(response));
            }
        }
    }

    /** Клиент бросает, не вернув стадии. */
    private void stubClientThrows(QueryKind query, Exception thrown) throws IOException {
        switch (query) {
            case SEARCH -> when(mockClient.search(any(SearchRequest.class), eq(ObjectNode.class))).thenThrow(thrown);
            case COUNT -> when(mockClient.count(any(CountRequest.class))).thenThrow(thrown);
        }
    }

    private static CompletableFuture<?> run(QueryKind query, OpenSearchEventLogQueryService service) {
        return switch (query) {
            case SEARCH -> service.searchEvents(EventLogSearchCriteria.defaults());
            case COUNT -> service.countEvents(EventLogSearchCriteria.defaults());
        };
    }

    private static double callsWithOutcome(SimpleMeterRegistry registry, String outcome) {
        return registry.get("onec.log.circuit.breaker.calls").tag("outcome", outcome).counter().count();
    }

    private SearchResponse<ObjectNode> buildSearchResponse(List<ObjectNode> sources, long totalCount) {
        List<Hit<ObjectNode>> hits = new java.util.ArrayList<>();
        for (int i = 0; i < sources.size(); i++) {
            ObjectNode src = sources.get(i);
            String hitId = String.valueOf(i + 1);
            Hit<ObjectNode> hit = Hit.of(h -> h
                    .index("test-index-all")
                    .id(hitId)
                    .source(src));
            hits.add(hit);
        }

        HitsMetadata<ObjectNode> hitsMetadata = HitsMetadata.of(h -> h
                .total(TotalHits.of(t -> t.value(totalCount).relation(TotalHitsRelation.Eq)))
                .hits(hits));

        return buildSearchResponseRaw(hitsMetadata);
    }

    private SearchResponse<ObjectNode> buildSearchResponseRaw(HitsMetadata<ObjectNode> hitsMetadata) {
        ShardStatistics shards = ShardStatistics.of(sh -> sh.total(1).successful(1).failed(0));
        return new SearchResponse.Builder<ObjectNode>()
                .hits(hitsMetadata)
                .took(10)
                .timedOut(false)
                .shards(shards)
                .build();
    }
}
