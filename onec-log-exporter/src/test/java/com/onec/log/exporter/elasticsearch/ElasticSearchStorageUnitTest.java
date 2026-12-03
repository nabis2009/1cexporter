package com.onec.log.exporter.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.IndexRequest;
import co.elastic.clients.util.ObjectBuilder;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.util.IndexGroupingUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import org.apache.http.StatusLine;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ElasticSearchStorageUnitTest {

    private ElasticSearchStorageSettings settings;
    private Logger logger;
    private ElasticsearchAsyncClient mockClient;
    private RestClient mockLowLevelClient;
    private ElasticSearchStorage storage;

    @BeforeEach
    void setUp() {
        settings = new ElasticSearchStorageSettings();
        settings.setIndex("test-index");
        settings.getNodes().add(new ElasticSearchNode("http://localhost:9200", AuthenticationType.NONE, null, null, null, null));

        logger = mock(Logger.class);
        mockClient = mock(ElasticsearchAsyncClient.class);
        mockLowLevelClient = mock(RestClient.class);

        storage = new ElasticSearchStorage(settings, logger, null, mockClient, mockLowLevelClient);
    }

    @Test
    void testCheckSettingsValidatesInputs() {
        ElasticSearchStorageSettings badSettings = new ElasticSearchStorageSettings();
        Assertions.assertThrows(IllegalArgumentException.class, () -> new ElasticSearchStorage(badSettings, logger));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testReadEventLogPositionAsyncNotFound() throws Exception {
        GetResponse<com.onec.log.exporter.auth.AbstractBulkStorage.CursorDoc> mockResponse = mock(GetResponse.class);
        when(mockResponse.found()).thenReturn(false);
        when(mockClient.get(any(java.util.function.Function.class), eq(com.onec.log.exporter.auth.AbstractBulkStorage.CursorDoc.class)))
                .thenReturn(CompletableFuture.completedFuture(mockResponse));

        EventLogPosition pos = storage.readEventLogPositionAsync().get(1, TimeUnit.SECONDS);
        Assertions.assertNull(pos);
    }

    /**
     * A cursor read that fails must not be reported as "no cursor": {@code EventLogExporter} treats
     * {@code null} as "first run" and re-reads the whole journal from the beginning (GitLab #74).
     */
    @Test
    @SuppressWarnings("unchecked")
    void testReadEventLogPositionAsyncPropagatesBackendFailure() {
        ElasticsearchException unavailable = mock(ElasticsearchException.class);
        when(unavailable.status()).thenReturn(503);
        when(mockClient.get(any(java.util.function.Function.class), eq(com.onec.log.exporter.auth.AbstractBulkStorage.CursorDoc.class)))
                .thenReturn(CompletableFuture.failedFuture(unavailable));

        ExecutionException thrown = Assertions.assertThrows(ExecutionException.class,
                () -> storage.readEventLogPositionAsync().get(1, TimeUnit.SECONDS));

        Assertions.assertInstanceOf(ElasticSearchStorageException.class, thrown.getCause());
        Assertions.assertSame(unavailable, thrown.getCause().getCause());
    }

    /**
     * The one read failure that genuinely means "no cursor": on a fresh deployment the cursor index
     * does not exist yet and the backend answers 404 with its own {@code index_not_found_exception}
     * (GitLab #74), which must keep starting from the beginning.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testReadEventLogPositionAsyncTreatsMissingCursorIndexAsNoCursor() throws Exception {
        when(mockClient.get(any(java.util.function.Function.class), eq(com.onec.log.exporter.auth.AbstractBulkStorage.CursorDoc.class)))
                .thenReturn(CompletableFuture.failedFuture(notFound("index_not_found_exception")));

        Assertions.assertNull(storage.readEventLogPositionAsync().get(1, TimeUnit.SECONDS));
    }

    /**
     * The same 404 arriving from in front of the cluster — a reverse proxy or gateway that does not
     * know the cursor route — is a configuration error, not an empty cursor (GitLab #76). The type
     * below is what the Elasticsearch client synthesizes for a 404 it could parse but that was not a
     * cluster error.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testReadEventLogPositionAsyncFailsOnA404ThatIsNotFromTheCluster() {
        ElasticsearchException proxy404 = notFound("http_status_404");
        when(mockClient.get(any(java.util.function.Function.class), eq(com.onec.log.exporter.auth.AbstractBulkStorage.CursorDoc.class)))
                .thenReturn(CompletableFuture.failedFuture(proxy404));

        ExecutionException thrown = Assertions.assertThrows(ExecutionException.class,
                () -> storage.readEventLogPositionAsync().get(1, TimeUnit.SECONDS));

        Assertions.assertInstanceOf(ElasticSearchStorageException.class, thrown.getCause());
    }

    /**
     * The mirror of {@link #testReadEventLogPositionAsyncPropagatesBackendFailure} on the write side
     * (GitLab #75): anything that is not a refusal has to reach {@code CursorWatermarkPersister} as a
     * failure, or it can neither count it nor hold the watermark for retry.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testSaveEventLogPositionPropagatesBackendFailure() {
        ElasticsearchException unavailable = mock(ElasticsearchException.class);
        when(unavailable.status()).thenReturn(503);
        when(mockClient.index(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.failedFuture(unavailable));

        ExecutionException thrown = Assertions.assertThrows(ExecutionException.class,
                () -> storage.saveEventLogPositionAsync(new EventLogPosition("00000009.lgp", 3000, 3000, 30))
                        .get(5, TimeUnit.SECONDS));

        Assertions.assertInstanceOf(ElasticSearchStorageException.class, thrown.getCause());
        Assertions.assertSame(unavailable, thrown.getCause().getCause());
    }

    /**
     * The refusal as the cluster actually delivers it (GitLab #75): a conditional cursor write that
     * loses to a newer document comes back undecoded, as the low-level client's
     * {@link org.elasticsearch.client.ResponseException}, not as an {@link ElasticsearchException}.
     * Classifying only the latter turned every straggler into a cursor failure.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testSaveEventLogPositionCompletesNormallyOnAnUndecodedVersionConflict() throws Exception {
        org.elasticsearch.client.ResponseException conflict =
                mock(org.elasticsearch.client.ResponseException.class);
        Response response = mock(Response.class);
        StatusLine statusLine = mock(StatusLine.class);
        when(statusLine.getStatusCode()).thenReturn(409);
        when(response.getStatusLine()).thenReturn(statusLine);
        when(conflict.getResponse()).thenReturn(response);
        when(mockClient.index(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.failedFuture(conflict));

        storage.saveEventLogPositionAsync(new EventLogPosition("00000009.lgp", 3000, 3000, 30))
                .get(5, TimeUnit.SECONDS);

        verify(logger).debug(anyString(), any(), eq(30L));
    }

    /**
     * A 404 carrying an error of the given type — built, not mocked, so the test is pinned to the
     * exception the client actually constructs rather than to a stubbed {@code error()}.
     */
    private static ElasticsearchException notFound(String errorType) {
        return new ElasticsearchException("es/get", ErrorResponse.of(r -> r
                .status(404)
                .error(e -> e.type(errorType).reason("no such index [.event-log-cursors]"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testWriteEventLogDataAsyncEmpty() throws Exception {
        storage.writeEventLogDataAsync(Collections.emptyList()).get(1, TimeUnit.SECONDS);
        verify(mockClient, never()).bulk(any(java.util.function.Function.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testWriteEventLogDataAsyncWithData() throws Exception {
        EventLogItem item = TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2023, 1, 1, 12, 0))
                .fileName("test.lgp")
                .id(1)
                .build();
        List<EventLogItem> items = Collections.singletonList(item);

        BulkResponse mockBulkResponse = mock(BulkResponse.class);
        when(mockBulkResponse.errors()).thenReturn(false);
        when(mockClient.bulk(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.completedFuture(mockBulkResponse));

        when(mockClient.index(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        storage.writeEventLogDataAsync(items).get(5, TimeUnit.SECONDS);

        verify(mockClient, times(1)).bulk(any(java.util.function.Function.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testSaveEventLogPositionConditionsWriteOnPositionId() throws Exception {
        when(mockClient.index(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        storage.saveEventLogPositionAsync(new EventLogPosition("00000010.lgp", 4000, 4000, 40))
                .get(5, TimeUnit.SECONDS);

        // Writing the position id as the external document version is what makes Elasticsearch reject a
        // straggler that would move the cursor backwards (GitLab #50).
        IndexRequest<?> request = captureIndexRequest();
        Assertions.assertEquals(VersionType.External, request.versionType());
        Assertions.assertEquals(40L, request.version());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testSaveEventLogPositionWritesUnconditionallyForNonPositiveId() throws Exception {
        when(mockClient.index(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        storage.saveEventLogPositionAsync(new EventLogPosition("00000010.lgp", 4000, 4000, 0))
                .get(5, TimeUnit.SECONDS);

        // Elasticsearch rejects version <= 0 outright; refusing to persist the cursor at all would be a
        // worse failure than the rollback the guard protects against.
        IndexRequest<?> request = captureIndexRequest();
        Assertions.assertNull(request.versionType());
        Assertions.assertNull(request.version());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testSaveEventLogPositionCompletesNormallyOnVersionConflict() throws Exception {
        ElasticsearchException conflict = mock(ElasticsearchException.class);
        when(conflict.status()).thenReturn(409);
        when(conflict.getMessage()).thenReturn("version conflict, current version [40] is higher");
        when(mockClient.index(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.failedFuture(conflict));

        // A rejected stale write is not a failure: the durable cursor is already newer, so the persister
        // has nothing to retry and must not count a cursor failure.
        storage.saveEventLogPositionAsync(new EventLogPosition("00000009.lgp", 3000, 3000, 30))
                .get(5, TimeUnit.SECONDS);

        verify(logger).debug(anyString(), any(), eq(30L));
        verify(logger, never()).warn(anyString(), any(), any());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private IndexRequest<?> captureIndexRequest() {
        ArgumentCaptor<java.util.function.Function> captor = ArgumentCaptor.forClass(java.util.function.Function.class);
        verify(mockClient).index(captor.capture());
        return (IndexRequest<?>) ((ObjectBuilder) captor.getValue().apply(new IndexRequest.Builder<>())).build();
    }

    @Test
    void testGetGroupedData() {
        EventLogItem item1 = TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2023, 1, 1, 10, 0))
                .build();
        EventLogItem item2 = TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2023, 1, 2, 10, 0))
                .build();
        List<EventLogItem> items = Arrays.asList(item1, item2);

        String baseIndex = "test-index";

        // Daily (D)
        Assertions.assertEquals(2, IndexGroupingUtils.group(items, baseIndex, "D").batches().size());

        // Hourly (H)
        Assertions.assertEquals(2, IndexGroupingUtils.group(items, baseIndex, "H").batches().size());

        // Monthly (M)
        Assertions.assertEquals(1, IndexGroupingUtils.group(items, baseIndex, "M").batches().size());

        // Default (all)
        Assertions.assertEquals(1, IndexGroupingUtils.group(items, baseIndex, "none").batches().size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testHandleBulkResponseErrors() {
        EventLogItem item = TestDataGenerator.builder()
                .dateTime(LocalDateTime.now())
                .build();
        List<EventLogItem> items = Collections.singletonList(item);

        // A real per-item error must be surfaced (not swallowed) so the exporter can spill it.
        var errorItem = mock(co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem.class);
        var errorInfo = mock(co.elastic.clients.elasticsearch._types.ErrorCause.class);
        lenient().when(errorItem.error()).thenReturn(errorInfo);
        lenient().when(errorInfo.reason()).thenReturn("test error");

        BulkResponse mockBulkResponse = mock(BulkResponse.class);
        when(mockBulkResponse.errors()).thenReturn(true);
        when(mockBulkResponse.items()).thenReturn(List.of(errorItem));

        when(mockClient.bulk(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.completedFuture(mockBulkResponse));

        Assertions.assertThrows(Exception.class, () -> storage.writeEventLogDataAsync(items).get(5, TimeUnit.SECONDS));
    }

    @Test
    void testFixIndexName() {
        Assertions.assertEquals("test_index", ElasticSearchClientFactory.fixIndexName("test index"));
        Assertions.assertEquals("test_index", ElasticSearchClientFactory.fixIndexName("test|index"));
        Assertions.assertEquals("abc", ElasticSearchClientFactory.fixIndexName("---abc"));
        Assertions.assertEquals("index", ElasticSearchClientFactory.fixIndexName("___index"));
    }

    @Test
    void testCreateIndexTemplateSync() throws Exception {
        Response mockResponse = mock(Response.class);
        StatusLine mockStatusLine = mock(StatusLine.class);
        when(mockStatusLine.getStatusCode()).thenReturn(200);
        when(mockResponse.getStatusLine()).thenReturn(mockStatusLine);

        when(mockLowLevelClient.performRequest(any(Request.class))).thenReturn(mockResponse);

        Method method = ElasticSearchStorage.class.getDeclaredMethod("createIndexTemplateSync");
        method.setAccessible(true);

        // Should return without exception
        method.invoke(storage);
        verify(mockLowLevelClient, times(1)).performRequest(any(Request.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testWriteFailsForSpillOnceRetriesRunOut() {
        storage.close();
        settings.setMaximumRetries(0);
        storage = new ElasticSearchStorage(settings, logger, null, mockClient, mockLowLevelClient);
        var bulkFailure = new RuntimeException("connection reset");
        when(mockClient.bulk(any(java.util.function.Function.class)))
                .thenReturn(CompletableFuture.failedFuture(bulkFailure));
        List<EventLogItem> items = List.of(TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2023, 1, 1, 12, 0))
                .fileName("test.lgp")
                .id(1)
                .build());

        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        ExecutionException ex = Assertions.assertThrows(ExecutionException.class,
                () -> future.get(5, TimeUnit.SECONDS));
        Assertions.assertInstanceOf(ElasticSearchStorageException.class, ex.getCause());
        // The bulk call's own failure. A retry would reconnect, and the reconnect replaces the mock
        // client with a real one, so the write would fail on the connection instead and the mock would
        // still see a single call. AbstractBulkStoragePartialFailureTest counts the attempts.
        assertThat(ex).rootCause().isSameAs(bulkFailure);
        verify(mockClient, times(1)).bulk(any(java.util.function.Function.class));
    }

    @Test
    void testClose() throws Exception {
        storage.close();
        verify(mockLowLevelClient).close();
    }

    @Test
    void testCloseCalledMultipleTimesShouldBeIdempotent() throws Exception {
        storage.close();
        storage.close();
        storage.close();

        verify(mockLowLevelClient, times(1)).close();
    }

    @Test
    void testCloseWhenNotConnectedShouldNotThrow() {
        ElasticSearchStorageSettings disconnectedSettings = new ElasticSearchStorageSettings();
        disconnectedSettings.setIndex("test-index");
        disconnectedSettings.getNodes().add(new ElasticSearchNode("http://localhost:9200", AuthenticationType.NONE, null, null, null, null));

        ElasticSearchStorage disconnectedStorage = new ElasticSearchStorage(disconnectedSettings, logger, null, null, null);

        org.assertj.core.api.Assertions.assertThatCode(disconnectedStorage::close).doesNotThrowAnyException();
    }
}
