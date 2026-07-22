package com.onec.log.exporter.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.GetResponse;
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
import org.slf4j.Logger;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
        Assertions.assertEquals(2, IndexGroupingUtils.groupByDateTimeSeparation(items, baseIndex, "D").size());

        // Hourly (H)
        Assertions.assertEquals(2, IndexGroupingUtils.groupByDateTimeSeparation(items, baseIndex, "H").size());

        // Monthly (M)
        Assertions.assertEquals(1, IndexGroupingUtils.groupByDateTimeSeparation(items, baseIndex, "M").size());

        // Default (all)
        Assertions.assertEquals(1, IndexGroupingUtils.groupByDateTimeSeparation(items, baseIndex, "none").size());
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
    void testRetryWrite() throws Exception {
        Method method = com.onec.log.exporter.auth.AbstractBulkStorage.class.getDeclaredMethod("retryWrite", List.class, int.class, int.class, Throwable.class);
        method.setAccessible(true);

        // Max retries reached
        CompletableFuture<?> future = (CompletableFuture<?>) method.invoke(storage, Collections.emptyList(), 0, 3, new RuntimeException());
        Assertions.assertTrue(future.isCompletedExceptionally());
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
