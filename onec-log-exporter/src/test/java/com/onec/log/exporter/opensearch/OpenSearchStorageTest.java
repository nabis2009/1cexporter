package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AbstractBulkStorage;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.util.IndexGroupingUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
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
import org.opensearch.client.opensearch._types.ErrorResponse;
import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.opensearch._types.VersionType;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.GetRequest;
import org.opensearch.client.opensearch.core.IndexRequest;
import org.opensearch.client.opensearch.core.IndexResponse;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.slf4j.Logger;

import java.io.IOException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.tripOpen;
import static org.assertj.core.api.Assertions.assertThat;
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
    void saveEventLogPositionAsync_shouldConditionTheWriteOnThePositionId() throws Exception {
        initStorage();
        when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(mock(IndexResponse.class)));

        storage.saveEventLogPositionAsync(new EventLogPosition("00000010.lgp", 4000, 4000, 40)).join();

        // Writing the position id as the external document version is what makes OpenSearch reject a
        // straggler that would move the cursor backwards (GitLab #50).
        IndexRequest<?> request = captureIndexRequest();
        assertEquals(VersionType.External, request.versionType());
        assertEquals(40L, request.version());
    }

    @Test
    void saveEventLogPositionAsync_whenIdIsNotPositive_shouldWriteUnconditionally() throws Exception {
        initStorage();
        when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.completedFuture(mock(IndexResponse.class)));

        storage.saveEventLogPositionAsync(new EventLogPosition("00000010.lgp", 4000, 4000, 0)).join();

        // OpenSearch rejects version <= 0 outright; refusing to persist the cursor at all would be a
        // worse failure than the rollback the guard protects against.
        IndexRequest<?> request = captureIndexRequest();
        assertNull(request.versionType());
        assertNull(request.version());
    }

    @Test
    void saveEventLogPositionAsync_whenTheWriteLosesToANewerCursor_shouldCompleteNormally() throws Exception {
        initStorage();
        OpenSearchException conflict = mock(OpenSearchException.class);
        when(conflict.status()).thenReturn(409);
        when(mockAsyncClient.index(ArgumentMatchers.<IndexRequest<Object>>any()))
                .thenReturn(CompletableFuture.failedFuture(conflict));

        // A rejected stale write is not a failure: the durable cursor is already newer, so the persister
        // has nothing to retry and must not count a cursor failure.
        assertDoesNotThrow(() ->
                storage.saveEventLogPositionAsync(new EventLogPosition("00000009.lgp", 3000, 3000, 30)).join());

        verify(mockLogger).debug(anyString(), any(), eq(30L));
        verify(mockLogger, never()).warn(anyString(), any(), any());
    }

    /**
     * A cursor read that fails must not be reported as "no cursor": {@code EventLogExporter} treats
     * {@code null} as "first run" and re-reads the whole journal from the beginning (GitLab #74).
     */
    @Test
    void readEventLogPositionAsync_whenTheBackendFails_shouldPropagateInsteadOfReportingNoCursor() throws Exception {
        initStorage();
        OpenSearchException unavailable = mock(OpenSearchException.class);
        when(unavailable.status()).thenReturn(503);
        when(mockAsyncClient.get(any(GetRequest.class), eq(AbstractBulkStorage.CursorDoc.class)))
                .thenReturn(CompletableFuture.failedFuture(unavailable));

        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS));

        assertInstanceOf(OpenSearchStorageException.class, thrown.getCause());
        assertSame(unavailable, thrown.getCause().getCause());
    }

    /** Same for the transport failing before the request leaves this process. */
    @Test
    void readEventLogPositionAsync_whenTheRequestCannotBeSent_shouldPropagateInsteadOfReportingNoCursor()
            throws Exception {
        initStorage();
        IOException unreachable = new IOException("connection refused");
        when(mockAsyncClient.get(any(GetRequest.class), eq(AbstractBulkStorage.CursorDoc.class)))
                .thenThrow(unreachable);

        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS));

        assertInstanceOf(OpenSearchStorageException.class, thrown.getCause());
        assertSame(unreachable, thrown.getCause().getCause());
    }

    /**
     * The one read failure that genuinely means "no cursor": on a fresh deployment the cursor index
     * does not exist yet and the backend answers 404 with its own {@code index_not_found_exception}
     * (GitLab #74), which must keep starting from the beginning.
     */
    @Test
    void readEventLogPositionAsync_whenTheCursorIndexIsMissing_shouldReportNoCursor() throws Exception {
        initStorage();
        when(mockAsyncClient.get(any(GetRequest.class), eq(AbstractBulkStorage.CursorDoc.class)))
                .thenReturn(CompletableFuture.failedFuture(notFound("index_not_found_exception")));

        assertNull(storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS));
    }

    /**
     * The same 404 arriving from in front of the cluster — a reverse proxy or gateway that does not
     * know the cursor route — is a configuration error, not an empty cursor (GitLab #76). The type
     * below is what the OpenSearch client synthesizes for a 404 it could parse but that was not a
     * cluster error; the Elasticsearch client spells that case differently, which is why the
     * classification keys off the cluster's type rather than off a list of foreign ones.
     */
    @Test
    void readEventLogPositionAsync_whenA404DoesNotComeFromTheCluster_shouldFail() throws Exception {
        initStorage();
        when(mockAsyncClient.get(any(GetRequest.class), eq(AbstractBulkStorage.CursorDoc.class)))
                .thenReturn(CompletableFuture.failedFuture(notFound("string_error")));

        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS));

        assertInstanceOf(OpenSearchStorageException.class, thrown.getCause());
    }

    /**
     * The save-path mirror of the read above (GitLab #75): a transport failure before the request
     * leaves this process used to be swallowed here with its own WARN and a normally-completed
     * future, so the persister recorded a cursor that was never written.
     */
    @Test
    void saveEventLogPositionAsync_whenTheRequestCannotBeSent_shouldFail() throws Exception {
        initStorage();
        IOException unreachable = new IOException("connection refused");
        when(mockAsyncClient.index(any(IndexRequest.class))).thenThrow(unreachable);

        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> storage.saveEventLogPositionAsync(new EventLogPosition("00000009.lgp", 3000, 3000, 30))
                        .get(5, TimeUnit.SECONDS));

        assertInstanceOf(OpenSearchStorageException.class, thrown.getCause());
        assertSame(unreachable, thrown.getCause().getCause());
    }

    /**
     * The refusal as the cluster actually delivers it (GitLab #75): a conditional cursor write that
     * loses to a newer document comes back undecoded, as the transport's
     * {@link org.opensearch.client.transport.httpclient5.ResponseException}, not as an
     * {@link OpenSearchException}. Classifying only the latter turned every straggler into a cursor
     * failure.
     */
    @Test
    void saveEventLogPositionAsync_whenTheWriteIsRefusedUndecoded_shouldCompleteNormally() throws Exception {
        initStorage();
        org.opensearch.client.transport.httpclient5.ResponseException conflict =
                mock(org.opensearch.client.transport.httpclient5.ResponseException.class);
        when(conflict.status()).thenReturn(409);
        when(mockAsyncClient.index(any(IndexRequest.class)))
                .thenReturn(CompletableFuture.failedFuture(conflict));

        storage.saveEventLogPositionAsync(new EventLogPosition("00000009.lgp", 3000, 3000, 30))
                .get(5, TimeUnit.SECONDS);

        verify(mockLogger).debug(anyString(), any(), eq(30L));
    }

    /**
     * A 404 carrying an error of the given type — built, not mocked, so the test is pinned to the
     * exception the client actually constructs rather than to a stubbed {@code error()}.
     */
    private static OpenSearchException notFound(String errorType) {
        return new OpenSearchException(ErrorResponse.of(r -> r
                .status(404)
                .error(e -> e.type(errorType).reason("no such index [.event-log-cursors]"))));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private IndexRequest<?> captureIndexRequest() throws Exception {
        ArgumentCaptor<IndexRequest> captor = ArgumentCaptor.forClass(IndexRequest.class);
        verify(mockAsyncClient).index(captor.capture());
        return captor.getValue();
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
    void writeEventLogDataAsync_whenBulkHasErrors_withEmptyItems_shouldFailForSpill() throws Exception {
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

        // errors()=true with no per-item detail: fail the batch so it reaches spill/replay and the
        // cursor holds. Previously this asserted success and the cursor advanced past rejected data.
        assertThrows(CompletionException.class, future::join);
        // One retry only — nothing was attributed, so a blind full-batch retry only multiplies duplicates.
        verify(mockAsyncClient, times(2)).bulk(any(BulkRequest.class));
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

    /**
     * A batch the backend keeps refusing is written again on every retry attempt and, once spilled, on
     * every replay tick. Red before issue #112's fix: each attempt logged a WARN per document and a
     * summary WARN, and each write an ERROR, so a hopeless spill batch refilled the log on every tick.
     * Three writes of two attempts each stand for the first write and two replays.
     */
    @Test
    void writeEventLogDataAsync_whenSameBatchRefusedAgain_logsTheRejectionAtWarnOnce() throws Exception {
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        initStorage();
        var items = List.of(createItem(1, "2023-01-10T10:00:00"));

        var errorItem = mock(BulkResponseItem.class);
        var errorCause = mock(ErrorCause.class);
        when(errorItem.error()).thenReturn(errorCause);
        when(errorCause.reason()).thenReturn("mapper_parsing_exception");
        var errorResponse = mock(BulkResponse.class);
        when(errorResponse.errors()).thenReturn(true);
        when(errorResponse.items()).thenReturn(List.of(errorItem));
        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse));

        for (int write = 0; write < 3; write++) {
            assertThrows(CompletionException.class, storage.writeEventLogDataAsync(items)::join);
        }

        assertEquals(1, logged("warn", "Index error doc"), "one WARN for the document, not one per attempt");
        assertEquals(5, logged("debug", "Index error doc"), "its repeats stay at DEBUG");
        assertEquals(1, logged("warn", "{} of {} items failed"), "the summary WARN once too");
        assertEquals(1, logged("error", "{} of {} items still failing"),
                "the batch's ERROR on the write that found the rejection, not on every replay");
    }

    /**
     * Whether the batch's final ERROR is news is decided by the attempts at that batch, not by the whole
     * write: an earlier batch of the same write that logged a new rejection and then went through says
     * nothing about this one. The February document is refused on an earlier write, so on the second
     * write its rejection is already in the log, while January's is new and accepted on retry.
     */
    @Test
    void writeEventLogDataAsync_whenEarlierBatchOfWriteReportedNews_keepsKnownBatchErrorAtDebug() throws Exception {
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        initStorage();
        var january = createItem(1, "2023-01-10T10:00:00");
        var february = createItem(2, "2023-02-10T10:00:00");

        var errorItem = mock(BulkResponseItem.class);
        var errorCause = mock(ErrorCause.class);
        when(errorItem.error()).thenReturn(errorCause);
        when(errorCause.reason()).thenReturn("mapper_parsing_exception");
        var refused = mock(BulkResponse.class);
        when(refused.errors()).thenReturn(true);
        when(refused.items()).thenReturn(List.of(errorItem));
        var accepted = mock(BulkResponse.class);
        when(accepted.errors()).thenReturn(false);
        // February alone, two attempts; then January refused and accepted, February refused twice.
        when(mockAsyncClient.bulk(any(BulkRequest.class))).thenReturn(
                CompletableFuture.completedFuture(refused), CompletableFuture.completedFuture(refused),
                CompletableFuture.completedFuture(refused), CompletableFuture.completedFuture(accepted),
                CompletableFuture.completedFuture(refused));

        assertThrows(CompletionException.class, storage.writeEventLogDataAsync(List.of(february))::join);
        assertThrows(CompletionException.class,
                storage.writeEventLogDataAsync(List.of(january, february))::join);

        assertEquals(2, logged("warn", "Index error doc"),
                "precondition: January's rejection is new on the second write, February's is not");
        assertEquals(1, logged("error", "{} of {} items still failing"),
                "February's ERROR on the first write only: January's news belongs to January's batch");
    }

    /** Calls of {@code level} on the storage's logger whose format starts with {@code formatPrefix}. */
    private long logged(String level, String formatPrefix) {
        return mockingDetails(mockLogger).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals(level))
                .filter(invocation -> invocation.getArguments().length > 0
                        && invocation.getArguments()[0] instanceof String format
                        && format.startsWith(formatPrefix))
                .count();
    }

    @Test
    void writeEventLogDataAsync_whenCircuitBreakerOpen_shouldRejectRequest() throws Exception {
        initStorage();

        var circuitBreaker = storage.getCircuitBreaker();

        tripOpen(circuitBreaker);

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

        var result = IndexGroupingUtils.group(List.of(item1, item2, item3), "eventlog", "D");

        assertEquals(2, result.batches().size());
    }

    @Test
    void getGroupedData_withHourlySeparation_shouldGroupByHour() {
        var item1 = createItem(1, "2023-01-01T10:00:00");
        var item2 = createItem(2, "2023-01-01T10:30:00");
        var item3 = createItem(3, "2023-01-01T11:00:00");

        var result = IndexGroupingUtils.group(List.of(item1, item2, item3), "eventlog", "H");

        assertEquals(2, result.batches().size());
    }

    @Test
    void getGroupedData_withNoSeparation_shouldReturnSingleBatch() {
        var item1 = createItem(1, "2023-01-01T10:00:00");
        var item2 = createItem(2, "2023-02-15T15:00:00");

        var result = IndexGroupingUtils.group(List.of(item1, item2), "eventlog", "none");

        assertEquals(1, result.batches().size());
    }

    @Test
    void writeEventLogDataAsync_whenBulkCallFailsPastRetries_shouldFailForSpill() throws Exception {
        when(settings.getMaximumRetries()).thenReturn(0);
        initStorage();
        var bulkFailure = new RuntimeException("connection reset");
        when(mockAsyncClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.failedFuture(bulkFailure));

        CompletableFuture<Void> future = storage.writeEventLogDataAsync(
                List.of(createItem(1, "2023-01-10T10:00:00")));

        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertTrue(ex.getCause() instanceof OpenSearchStorageException);
        // The bulk call's own failure. A retry would reconnect, and the reconnect replaces the mock
        // client with a real one, so the write would fail on the connection instead and the mock would
        // still see a single call. AbstractBulkStoragePartialFailureTest counts the attempts.
        assertThat(ex).rootCause().isSameAs(bulkFailure);
        verify(mockAsyncClient, times(1)).bulk(any(BulkRequest.class));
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
