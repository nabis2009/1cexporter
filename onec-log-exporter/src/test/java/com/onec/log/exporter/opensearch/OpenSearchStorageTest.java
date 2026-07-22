package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.util.IndexGroupingUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch._types.ErrorCause;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.IndexRequest;
import org.opensearch.client.opensearch.core.IndexResponse;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.slf4j.Logger;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import org.mockito.ArgumentMatchers;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OpenSearchStorageTest {

    private static final String TEST_INDEX = "test-index";

    @Mock
    private OpenSearchAsyncClient mockAsyncClient;
    @Mock
    private Logger mockLogger;
    @Mock
    private OpenSearchStorageSettings settings;

    @Captor
    private ArgumentCaptor<BulkRequest> bulkRequestCaptor;

    private OpenSearchStorage storage;

    @BeforeEach
    void setUp() {
        lenient().when(settings.getNodes()).thenReturn(List.of(
                new OpenSearchNode("http://localhost:9200", AuthenticationType.NONE, null, null, null, null)
        ));
        lenient().when(settings.getIndex()).thenReturn(TEST_INDEX);
        lenient().when(settings.getMaximumRetries()).thenReturn(1);
        lenient().when(settings.getMaxRetryTimeout()).thenReturn(Duration.ofSeconds(5));
        lenient().when(settings.getSeparation()).thenReturn("M");
        lenient().when(settings.getRetryBaseDelayMs()).thenReturn(1000L);
        lenient().when(settings.getCircuitBreakerFailureThreshold()).thenReturn(5);
        lenient().when(settings.getCircuitBreakerWaitDurationSec()).thenReturn(30);
        lenient().when(settings.getCircuitBreakerPermittedCallsInHalfOpen()).thenReturn(2);
    }

    @AfterEach
    void tearDown() {
        if (storage != null) {
            storage.close();
            storage = null;
        }
    }

    private void initStorage() {
        storage = new TestableOpenSearchStorage(settings, mockLogger, null, mockAsyncClient, null, null);
    }

    /**
     * Test subclass that exposes the protected constructor.
     */
    private static class TestableOpenSearchStorage extends OpenSearchStorage {
        TestableOpenSearchStorage(OpenSearchStorageSettings settings, org.slf4j.Logger logger,
                                  com.onec.log.exporter.metrics.ExportMetrics metrics,
                                  OpenSearchAsyncClient asyncClient,
                                  org.opensearch.client.opensearch.OpenSearchClient syncClient,
                                  org.opensearch.client.transport.OpenSearchTransport transport) {
            super(settings, logger, metrics, asyncClient, syncClient, transport);
        }
    }

    @Test
    void writeEventLogDataAsync_whenEmptyList_shouldReturnCompletedFuture() {
        initStorage();

        CompletableFuture<Void> future = storage.writeEventLogDataAsync(Collections.emptyList());

        assertDoesNotThrow(future::join);
        verifyNoInteractions(mockAsyncClient);
    }

    @Test
    void writeEventLogDataAsync_whenNullList_shouldReturnCompletedFuture() {
        initStorage();

        CompletableFuture<Void> future = storage.writeEventLogDataAsync(null);

        assertDoesNotThrow(future::join);
        verifyNoInteractions(mockAsyncClient);
    }

    @Test
    void constructor_withEmptyNodes_shouldThrowException() {
        when(settings.getNodes()).thenReturn(Collections.emptyList());

        var ex = assertThrows(IllegalArgumentException.class, () -> new OpenSearchStorage(settings, mockLogger));
        assertEquals("OpenSearch hosts are not specified", ex.getMessage());
    }

    @Test
    void constructor_withEmptyIndex_shouldThrowException() {
        when(settings.getIndex()).thenReturn("");

        var ex = assertThrows(IllegalArgumentException.class, () -> new OpenSearchStorage(settings, mockLogger));
        assertEquals("OpenSearch index name is not specified", ex.getMessage());
    }

    @Test
    void fixIndexName_shouldRemoveInvalidCharsAndPrefixes() throws Exception {
        when(settings.getIndex()).thenReturn("-+bad_index*name<>/\\|");
        initStorage();

        var items = List.of(createItem(1, "2023-01-10T10:00:00"));
        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);

        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(bulkResponse));
        var indexResponse = mock(IndexResponse.class);
        lenient().when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(indexResponse));

        storage.writeEventLogDataAsync(items).join();

        verify(mockAsyncClient).bulk((BulkRequest) argThat(req -> {
            if (req instanceof BulkRequest bulkReq) {
                String index = bulkReq.index();
                assertNotNull(index, "Index should not be null");
                assertTrue(index.startsWith("bad_index_name_"), "Index should start with sanitized name");
                return true;
            }
            return false;
        }));
    }

    @Test
    void getCircuitBreakerState_shouldReturnClosedInitially() {
        initStorage();

        assertEquals(com.onec.log.exporter.circuitbreaker.CircuitBreaker.State.CLOSED,
                storage.getCircuitBreakerState());
    }

    @Test
    void close_shouldNotThrow() {
        initStorage();

        assertDoesNotThrow(() -> storage.close());
    }

    @Test
    void close_shouldBeIdempotent() {
        initStorage();

        assertDoesNotThrow(() -> {
            storage.close();
            storage.close();
            storage.close();
        });
    }

    @Test
    void writeEventLogDataAsync_afterClose_shouldReturnFailedFuture() {
        initStorage();
        storage.close();

        var items = List.of(createItem(1, "2023-01-10T10:00:00"));
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertInstanceOf(OpenSearchStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("closed"));
        verifyNoInteractions(mockAsyncClient);
    }

    @Test
    void writeEventLogDataAsync_whenDeterministicIdsDisabled_shouldOmitDocumentId() throws Exception {
        when(settings.isDeterministicIds()).thenReturn(false);
        initStorage();
        var items = List.of(createItem(1, "2023-01-10T10:00:00"));

        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);
        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(bulkResponse));
        var indexResponse = mock(IndexResponse.class);
        lenient().when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(indexResponse));

        storage.writeEventLogDataAsync(items).join();

        verify(mockAsyncClient).bulk(bulkRequestCaptor.capture());
        var op = bulkRequestCaptor.getValue().operations().get(0);
        assertNull(op.index().id(),
                "When deterministicIds=false, document id should not be set (auto-generated)");
    }

    @Test
    void writeEventLogDataAsync_whenDeterministicIdsEnabled_shouldSetDeterministicDocumentId() throws Exception {
        when(settings.isDeterministicIds()).thenReturn(true);
        initStorage();
        var item = createItem(42, "2023-01-10T10:00:00");
        var items = List.of(item);

        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);
        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(bulkResponse));
        var indexResponse = mock(IndexResponse.class);
        lenient().when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(indexResponse));

        storage.writeEventLogDataAsync(items).join();

        verify(mockAsyncClient).bulk(bulkRequestCaptor.capture());
        var op = bulkRequestCaptor.getValue().operations().get(0);
        assertNotNull(op.index().id(),
                "When deterministicIds=true, document id should be set");
        assertTrue(op.index().id().endsWith("_" + item.getEndPosition()),
                "Document id should end with '_<endPosition>'");
    }

    @Test
    void writeEventLogDataAsync_whenStorageQualifierSet_shouldPrefixDocumentIdForIsolation() throws Exception {
        String qualifier = "ib0123456789abcd";
        when(settings.isDeterministicIds()).thenReturn(true);
        when(settings.getStorageQualifier()).thenReturn(qualifier);
        initStorage();
        var item = createItem(42, "2023-01-10T10:00:00");

        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);
        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(bulkResponse));
        var indexResponse = mock(IndexResponse.class);
        lenient().when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(indexResponse));

        storage.writeEventLogDataAsync(List.of(item)).join();

        verify(mockAsyncClient).bulk(bulkRequestCaptor.capture());
        String id = bulkRequestCaptor.getValue().operations().get(0).index().id();
        assertNotNull(id);
        assertTrue(id.startsWith(qualifier + "_"),
                "Document id must be prefixed with the storage qualifier for cross-infobase isolation, was: " + id);
        assertTrue(id.endsWith("_" + item.getEndPosition()),
                "Document id should still end with '_<endPosition>'");
    }

    @Test
    void writeEventLogDataAsync_whenSuccessful_shouldWriteInBatches() throws Exception {
        initStorage();
        var items = List.of(
                createItem(1, "2023-01-10T10:00:00"),
                createItem(2, "2023-01-15T11:00:00"),
                createItem(3, "2023-02-20T12:00:00")
        );
        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);

        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(bulkResponse));
        var indexResponse = mock(IndexResponse.class);
        lenient().when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(indexResponse));

        storage.writeEventLogDataAsync(items).join();

        verify(mockAsyncClient, times(2)).bulk(bulkRequestCaptor.capture());
        List<BulkRequest> capturedRequests = bulkRequestCaptor.getAllValues();

        assertEquals(2, capturedRequests.size());
        assertEquals(TEST_INDEX + "-202301", capturedRequests.get(0).index());
        assertEquals(2, capturedRequests.get(0).operations().size());
        assertEquals(TEST_INDEX + "-202302", capturedRequests.get(1).index());
        assertEquals(1, capturedRequests.get(1).operations().size());
    }

    @Test
    void writeEventLogDataAsync_whenBulkHasErrors_withEmptyItems_shouldSucceed() throws Exception {
        initStorage();
        var items = List.of(createItem(1, "2023-01-10T10:00:00"));

        var errorResponse = mock(BulkResponse.class);
        when(errorResponse.errors()).thenReturn(true);
        when(errorResponse.items()).thenReturn(Collections.emptyList());

        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse));
        var indexResponse = mock(IndexResponse.class);
        lenient().when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(indexResponse));

        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        assertDoesNotThrow(future::join);
        verify(mockAsyncClient, times(1)).bulk(any(BulkRequest.class));
    }

    @Test
    void writeEventLogDataAsync_whenBulkHasRealErrors_shouldRetryAndLogLostItems() throws Exception {
        initStorage();
        var items = List.of(createItem(1, "2023-01-10T10:00:00"));

        var errorItem = mock(BulkResponseItem.class);
        var errorCause = mock(ErrorCause.class);
        when(errorItem.error()).thenReturn(errorCause);
        when(errorCause.reason()).thenReturn("test error");

        var errorResponse = mock(BulkResponse.class);
        when(errorResponse.errors()).thenReturn(true);
        when(errorResponse.items()).thenReturn(List.of(errorItem));

        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse));
        var indexResponse = mock(IndexResponse.class);
        lenient().when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(indexResponse));

        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        // After retry exhaustion the failure is propagated (not swallowed) so the exporter
        // can spill the batch; the storage still attempted the configured number of retries.
        assertThrows(CompletionException.class, future::join);
        verify(mockAsyncClient, times(2)).bulk(any(BulkRequest.class));
    }

    @Test
    void writeEventLogDataAsync_whenCircuitBreakerOpen_shouldRejectRequest() throws Exception {
        initStorage();

        var circuitBreakerField = com.onec.log.exporter.auth.AbstractBulkStorage.class.getDeclaredField("circuitBreaker");
        circuitBreakerField.setAccessible(true);
        var circuitBreaker = (CircuitBreaker) circuitBreakerField.get(storage);

        for (int i = 0; i < 6; i++) {
            circuitBreaker.recordFailure();
        }

        assertEquals(CircuitBreaker.State.OPEN, storage.getCircuitBreakerState());

        var items = List.of(createItem(1, "2023-01-10T10:00:00"));
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertTrue(ex.getCause() instanceof CircuitBreakerOpenException);
    }

    @Test
    void getGroupedData_withDailySeparation_shouldGroupByDay() {
        var item1 = createItem(1, "2023-01-01T10:00:00");
        var item2 = createItem(2, "2023-01-01T15:00:00");
        var item3 = createItem(3, "2023-01-02T10:00:00");

        var result = IndexGroupingUtils.groupByDateTimeSeparation(List.of(item1, item2, item3), "eventlog", "D");

        assertEquals(2, result.size());
    }

    @Test
    void getGroupedData_withHourlySeparation_shouldGroupByHour() {
        var item1 = createItem(1, "2023-01-01T10:00:00");
        var item2 = createItem(2, "2023-01-01T10:30:00");
        var item3 = createItem(3, "2023-01-01T11:00:00");

        var result = IndexGroupingUtils.groupByDateTimeSeparation(List.of(item1, item2, item3), "eventlog", "H");

        assertEquals(2, result.size());
    }

    @Test
    void getGroupedData_withNoSeparation_shouldReturnSingleBatch() {
        var item1 = createItem(1, "2023-01-01T10:00:00");
        var item2 = createItem(2, "2023-02-15T15:00:00");

        var result = IndexGroupingUtils.groupByDateTimeSeparation(List.of(item1, item2), "eventlog", "none");

        assertEquals(1, result.size());
    }

    @Test
    void retryWrite_whenMaxRetriesReached_shouldFail() throws Exception {
        initStorage();

        Method method = com.onec.log.exporter.auth.AbstractBulkStorage.class.getDeclaredMethod(
                "retryWrite", List.class, int.class, int.class, Throwable.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        CompletableFuture<Void> future = (CompletableFuture<Void>) method.invoke(
                storage, Collections.emptyList(), 0, 3, new RuntimeException("test"));

        assertTrue(future.isCompletedExceptionally());
        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertTrue(ex.getCause() instanceof OpenSearchStorageException);
    }

    @Test
    void constructor_withNullIndex_shouldThrowException() {
        when(settings.getIndex()).thenReturn(null);

        assertThrows(NullPointerException.class, () -> new OpenSearchStorage(settings, mockLogger));
    }

    @Test
    void writeEventLogDataAsync_whenBulkFails_shouldPropagateFailureForSpill() throws Exception {
        // Zero retries means fail immediately. The storage must NOT silently drop items as lost.
        // It surfaces the failure so the exporter spill and replay layer can persist them.
        when(settings.getMaximumRetries()).thenReturn(0);
        MeterRegistry meterRegistry = new SimpleMeterRegistry();
        ExportMetrics exportMetrics = new ExportMetrics(meterRegistry);
        storage = new TestableOpenSearchStorage(settings, mockLogger, exportMetrics, mockAsyncClient, null, null);

        var items = List.of(createItem(1, "2023-01-10T10:00:00"));

        var errorItem = mock(BulkResponseItem.class);
        var errorCause = mock(ErrorCause.class);
        when(errorItem.error()).thenReturn(errorCause);
        when(errorCause.reason()).thenReturn("test error");

        var errorResponse = mock(BulkResponse.class);
        when(errorResponse.errors()).thenReturn(true);
        when(errorResponse.items()).thenReturn(List.of(errorItem));

        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse));

        var future = storage.writeEventLogDataAsync(items);
        assertThrows(CompletionException.class, future::join,
                "Bulk failure after retries must propagate, not be swallowed as lost");

        Counter lostCounter = meterRegistry.find("onec.log.events.lost").counter();
        assertTrue(lostCounter == null || lostCounter.count() == 0.0,
                "Storage must not record lost items itself; spill/exporter owns that decision");
    }

    @Test
    void globMatches_escapesRegexMetacharactersSoTemplateConflictDetectionHasNoFalsePositives() throws Exception {
        // Guards warnOnConflictingTemplates: template glob patterns must treat regex metacharacters
        // (. [ ] ( ) ^ $) literally, otherwise '.' would match any char and produce spurious conflict
        // WARNs (e.g. 'event.log-*' falsely matching 'eventXlog-000000').
        Method globMatches = OpenSearchStorage.class.getDeclaredMethod("globMatches", String.class, String.class);
        globMatches.setAccessible(true);

        // '.' is literal, not "any char".
        assertTrue((boolean) globMatches.invoke(null, "event.log-*", "event.log-000000"));
        assertFalse((boolean) globMatches.invoke(null, "event.log-*", "eventXlog-000000"),
                "'.' must be escaped — it must not match an arbitrary character");

        // Bracket metacharacters are literal too.
        assertTrue((boolean) globMatches.invoke(null, "event[1]-*", "event[1]-000000"));
        assertFalse((boolean) globMatches.invoke(null, "event[1]-*", "event1-000000"));

        // Glob wildcards still work as wildcards.
        assertTrue((boolean) globMatches.invoke(null, "foo-*", "foo-bar"));
        assertTrue((boolean) globMatches.invoke(null, "foo-?", "foo-1"));
        assertFalse((boolean) globMatches.invoke(null, "foo-?", "foo-12"),
                "'?' must match exactly one character");
    }

    private EventLogItem createItem(long id, String dateTime) {
        return TestDataGenerator.builder()
                .id(id)
                .dateTime(LocalDateTime.parse(dateTime))
                .fileName("file" + id)
                .endPosition(id * 100)
                .build();
    }
}
