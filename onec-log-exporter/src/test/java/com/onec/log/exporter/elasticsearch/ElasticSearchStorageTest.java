package com.onec.log.exporter.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ElasticSearchStorageTest {

    private static final String TEST_INDEX = "test-index";

    @Mock
    private ElasticsearchAsyncClient mockClient;
    @Mock
    private RestClient mockRestClient;
    @Mock
    private Logger mockLogger;
    @Mock
    private ElasticSearchStorageSettings settings;

    @Captor
    private ArgumentCaptor<BulkRequest> bulkRequestCaptor;

    private ElasticSearchStorage storage;

    @BeforeEach
    void setUp() {
        lenient().when(settings.getNodes()).thenReturn(List.of(new ElasticSearchNode("http://localhost:9200", AuthenticationType.NONE, null, null, null, null)));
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

    @SuppressWarnings("unchecked")
    private void initStorage() {
        doCallRealMethod().when(mockClient).bulk(any(Function.class));
        storage = new ElasticSearchStorage(settings, mockLogger, null, mockClient, mockRestClient);

        // Mock index() for saveEventLogPositionAsync
        lenient().when(mockClient.index(any(Function.class))).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void writeEventLogDataAsync_whenDeterministicIdsDisabled_shouldOmitDocumentId() {
        when(settings.isDeterministicIds()).thenReturn(false);
        initStorage();
        var items = List.of(createItem(1, "2023-01-10T10:00:00"));

        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);
        when(mockClient.bulk(any(BulkRequest.class))).thenReturn(CompletableFuture.completedFuture(bulkResponse));

        storage.writeEventLogDataAsync(items).join();

        verify(mockClient).bulk(bulkRequestCaptor.capture());
        var op = bulkRequestCaptor.getValue().operations().get(0);
        assertNull(op.index().id(),
                "When deterministicIds=false, document id should not be set (auto-generated)");
    }

    @Test
    void writeEventLogDataAsync_whenDeterministicIdsEnabled_shouldSetDeterministicDocumentId() {
        when(settings.isDeterministicIds()).thenReturn(true);
        initStorage();
        var item = createItem(42, "2023-01-10T10:00:00");
        var items = List.of(item);

        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);
        when(mockClient.bulk(any(BulkRequest.class))).thenReturn(CompletableFuture.completedFuture(bulkResponse));

        storage.writeEventLogDataAsync(items).join();

        verify(mockClient).bulk(bulkRequestCaptor.capture());
        var op = bulkRequestCaptor.getValue().operations().get(0);
        assertNotNull(op.index().id(),
                "When deterministicIds=true, document id should be set");
        assertTrue(op.index().id().endsWith("_" + item.getEndPosition()),
                "Document id should end with '_<endPosition>'");
    }

    @Test
    void writeEventLogDataAsync_whenSuccessful_shouldWriteInBatches() {
        // Arrange
        initStorage();
        var items = List.of(
                createItem(1, "2023-01-10T10:00:00"),
                createItem(2, "2023-01-15T11:00:00"),
                createItem(3, "2023-02-20T12:00:00")
        );
        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);
        when(mockClient.bulk(any(BulkRequest.class))).thenReturn(CompletableFuture.completedFuture(bulkResponse));

        // Act
        storage.writeEventLogDataAsync(items).join();

        // Assert
        verify(mockClient, times(2)).bulk(bulkRequestCaptor.capture());
        List<BulkRequest> capturedRequests = bulkRequestCaptor.getAllValues();

        assertEquals(2, capturedRequests.size());
        assertEquals(TEST_INDEX + "-202301", capturedRequests.get(0).index());
        assertEquals(2, capturedRequests.get(0).operations().size());
        assertEquals(TEST_INDEX + "-202302", capturedRequests.get(1).index());
        assertEquals(1, capturedRequests.get(1).operations().size());
    }

    @Test
    void writeEventLogDataAsync_whenBulkHasErrors_withEmptyItems_shouldFailForSpill() {
        // Arrange
        initStorage();
        var items = List.of(createItem(1, "2023-01-10T10:00:00"));

        var errorResponse = mock(BulkResponse.class);
        when(errorResponse.errors()).thenReturn(true);
        when(errorResponse.items()).thenReturn(Collections.emptyList());

        when(mockClient.bulk(any(BulkRequest.class))).thenReturn(CompletableFuture.completedFuture(errorResponse));

        // Act - errors()=true with no per-item detail: the response contradicts itself and cannot be
        // used to decide what was persisted.
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        // Assert - the batch must fail so FallbackEventLogWriter spills it and the cursor holds.
        // Previously this asserted success, which advanced the cursor past rejected data.
        assertThrows(CompletionException.class, future::join);
        // One retry only, not maximumRetries: nothing was attributed, so retrying the whole batch
        // blindly would just multiply duplicates.
        verify(mockClient, times(2)).bulk(any(BulkRequest.class));
    }

    @Test
    void writeEventLogDataAsync_whenBulkHasRealErrors_shouldLogLostItems() {
        // Arrange
        initStorage();
        var items = List.of(createItem(1, "2023-01-10T10:00:00"));

        var errorItem = mock(co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem.class);
        var errorInfo = mock(co.elastic.clients.elasticsearch._types.ErrorCause.class);
        when(errorItem.error()).thenReturn(errorInfo);
        when(errorInfo.reason()).thenReturn("test error");

        var errorResponse = mock(BulkResponse.class);
        when(errorResponse.errors()).thenReturn(true);
        when(errorResponse.items()).thenReturn(List.of(errorItem));

        when(mockClient.bulk(any(BulkRequest.class)))
                .thenReturn(CompletableFuture.completedFuture(errorResponse));

        // Act - with maximumRetries=1, first attempt (0) retries, second attempt (1) exhausts retries
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        // Assert - after retry exhaustion the failure propagates so the exporter can spill the
        // batch (no silent loss); the storage still attempted the configured retries.
        assertThrows(CompletionException.class, future::join);
        verify(mockClient, times(2)).bulk(any(BulkRequest.class));
    }

    @Test
    void constructor_withEmptyNodes_shouldThrowException() {
        when(settings.getNodes()).thenReturn(Collections.emptyList());
        var ex = assertThrows(IllegalArgumentException.class, () -> new ElasticSearchStorage(settings, mockLogger));
        assertEquals("ElasticSearch hosts are not specified", ex.getMessage());
    }

    @Test
    void constructor_withEmptyIndex_shouldThrowException() {
        when(settings.getIndex()).thenReturn("");
        var ex = assertThrows(IllegalArgumentException.class, () -> new ElasticSearchStorage(settings, mockLogger));
        assertEquals("ElasticSearch index name is not specified", ex.getMessage());
    }

    @Test
    void fixIndexName_shouldRemoveInvalidCharsAndPrefixes() {
        when(settings.getIndex()).thenReturn("-+bad_index*name<>/\\|");

        initStorage();
        var items = List.of(createItem(1, "2023-01-10T10:00:00"));
        var bulkResponse = mock(BulkResponse.class);
        when(bulkResponse.errors()).thenReturn(false);
        when(mockClient.bulk(any(BulkRequest.class))).thenReturn(CompletableFuture.completedFuture(bulkResponse));

        storage.writeEventLogDataAsync(items).join();

        verify(mockClient).bulk(bulkRequestCaptor.capture());
        var capturedRequest = bulkRequestCaptor.getValue();
        String index = capturedRequest.index();
        assertNotNull(index, "Index should not be null");
        assertTrue(index.startsWith("bad_index_name_"));
    }

    @Test
    void writeEventLogDataAsync_afterClose_shouldReturnFailedFuture() {
        storage = new ElasticSearchStorage(settings, mockLogger, null, mockClient, mockRestClient);
        storage.close();

        var items = List.of(createItem(1, "2023-01-10T10:00:00"));
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertInstanceOf(ElasticSearchStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("closed"));
    }

    @Test
    void close_shouldBeIdempotent() {
        storage = new ElasticSearchStorage(settings, mockLogger, null, mockClient, mockRestClient);

        assertDoesNotThrow(() -> {
            storage.close();
            storage.close();
            storage.close();
        });
    }

    @Test
    void indexTemplateResource_shouldFormatWithIndexAndRefreshInterval() throws Exception {
        // Guards against regressions where someone adds a literal '%' to the JSON template
        // without escaping it as '%%' — that would crash createIndexTemplateSync at runtime
        // with MissingFormatArgumentException / UnknownFormatConversionException.
        try (var is = ElasticSearchStorage.class.getClassLoader()
                .getResourceAsStream("elasticsearch/index-template.json")) {
            assertNotNull(is, "index-template.json must exist on the classpath");
            String raw = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String formatted = raw.formatted("my-index", "30s");
            assertTrue(formatted.contains("\"my-index-*\""),
                    "index pattern placeholder must be substituted");
            assertTrue(formatted.contains("\"30s\""),
                    "refresh_interval placeholder must be substituted");
            assertFalse(formatted.contains("%s"),
                    "no unsubstituted placeholders must remain");
        }
    }

    private EventLogItem createItem(long id, String dateTime) {
        return TestDataGenerator.builder()
                .id(id)
                .dateTime(LocalDateTime.parse(dateTime))
                .fileName("file" + id)
                .build();
    }
}
