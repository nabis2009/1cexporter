package com.onec.log.exporter.victorialogs;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
@ExtendWith(MockitoExtension.class)
class VictoriaLogsStorageTest {

    @TempDir
    Path tempDir;

    @Mock
    private HttpClient httpClient;

    @Mock
    private HttpResponse<String> httpResponse;

    @Mock
    private ExportMetrics metrics;

    @Mock(strictness = Mock.Strictness.LENIENT)
    private LogstashCursorStorage cursorStorage;

    private VictoriaLogsStorageSettings settings;
    private VictoriaLogsNode node;
    private VictoriaLogsStorage storage;

    @BeforeEach
    void setUp() {
        node = new VictoriaLogsNode(
                "http://localhost:9428",
                AuthenticationType.NONE,
                null, null, null, null, null
        );

        settings = new VictoriaLogsStorageSettings();
        settings.setNodes(List.of(node));
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(5));
        settings.setBatchTimeout(Duration.ofSeconds(30));
        settings.setGzipEnabled(false);
        settings.setDatabaseName("testdb");
    }

    @AfterEach
    void tearDown() {
        if (storage != null) {
            storage.close();
            storage = null;
        }
    }

    @Test
    void shouldThrowWhenNoNodesConfigured() {
        VictoriaLogsStorageSettings emptySettings = new VictoriaLogsStorageSettings();
        emptySettings.setNodes(List.of());
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(IllegalArgumentException.class, () ->
                new VictoriaLogsStorage(emptySettings, cursorPath));
    }

    @Test
    void shouldThrowWhenNodeHostIsBlank() {
        VictoriaLogsNode blankNode = new VictoriaLogsNode("", AuthenticationType.NONE,
                null, null, null, null, null);
        settings.setNodes(List.of(blankNode));
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(IllegalArgumentException.class, () ->
                new VictoriaLogsStorage(settings, cursorPath));
    }

    @Test
    void shouldThrowWhenSettingsIsNull() {
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(NullPointerException.class, () ->
                new VictoriaLogsStorage(null, cursorPath));
    }

    @Test
    void shouldThrowWhenCursorPathIsNull() {
        assertThrows(NullPointerException.class, () ->
                new VictoriaLogsStorage(settings, null));
    }

    @Test
    void shouldReturnCompletedFutureForEmptyList() throws ExecutionException, InterruptedException {
        storage = createTestStorage();

        CompletableFuture<Void> result = storage.writeEventLogDataAsync(List.of());

        assertNotNull(result);
        assertNull(result.get());
    }

    @Test
    void shouldReturnCompletedFutureForNullList() throws ExecutionException, InterruptedException {
        storage = createTestStorage();

        CompletableFuture<Void> result = storage.writeEventLogDataAsync(null);

        assertNotNull(result);
        assertNull(result.get());
    }

    @Test
    void shouldWriteEventsSuccessfully() throws Exception {
        stubSuccessfulHttpResponse();

        storage = createTestStorage();
        List<EventLogItem> items = List.of(createTestEvent(1L));

        CompletableFuture<Void> result = storage.writeEventLogDataAsync(items);
        result.get();

        verify(httpClient).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        verify(cursorStorage, never()).savePositionAsync(any(EventLogPosition.class)); // cursor is persisted by the exporter watermark, not by write
    }

    @Test
    void shouldReadPositionFromCursorStorage() throws ExecutionException, InterruptedException {
        EventLogPosition position = new EventLogPosition("test.lgp", 100L, 10L, 1L);
        when(cursorStorage.readPositionAsync()).thenReturn(CompletableFuture.completedFuture(position));

        storage = createTestStorage();
        EventLogPosition result = storage.readEventLogPositionAsync().get();

        assertNotNull(result);
        assertEquals("test.lgp", result.getFileName());
        assertEquals(100L, result.getEndPosition());
        verify(cursorStorage).readPositionAsync();
    }

    @Test
    void shouldReturnNullWhenNoPositionStored() throws ExecutionException, InterruptedException {
        when(cursorStorage.readPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));

        storage = createTestStorage();
        EventLogPosition result = storage.readEventLogPositionAsync().get();

        assertNull(result);
    }

    @Test
    void shouldInitiallyHaveClosedCircuitBreaker() {
        storage = createTestStorage();
        assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
    }

    @Test
    void shouldReturnCursorStorage() {
        storage = createTestStorage();
        assertNotNull(storage.getCursorStorage());
        assertSame(cursorStorage, storage.getCursorStorage());
    }

    @Test
    void shouldCloseWithoutError() {
        storage = createTestStorage();
        assertDoesNotThrow(storage::close);
    }

    @Test
    void closeShouldBeIdempotent() {
        storage = createTestStorage();
        assertDoesNotThrow(() -> {
            storage.close();
            storage.close();
            storage.close();
        });
    }

    @Test
    void shouldReturnFailedFutureAfterClose() {
        storage = createTestStorage();
        storage.close();

        List<EventLogItem> items = List.of(createTestEvent(1L));
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertInstanceOf(VictoriaLogsStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("closed"));
    }

    @Test
    void shouldFailAfterMaxRetriesWithoutRecordingLostItems() {
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection failed")));

        storage = createTestStorageWithRetries(0);
        List<EventLogItem> items = List.of(createTestEvent(1L));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> storage.writeEventLogDataAsync(items).get());

        assertInstanceOf(VictoriaLogsStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("Failed to send payload"));

        verify(metrics, never()).recordLostItems(anyString(), anyInt());
        verify(metrics, never()).recordLostItems(anyString(), anyString(), anyInt());
        verify(cursorStorage, never()).savePositionAsync(any(EventLogPosition.class));
    }

    @Nested
    @DisplayName("Cursor Save Failure Tests")
    class CursorSaveFailureTests {

        @Test
        @DisplayName("Write succeeds without touching the cursor (cursor is exporter-driven)")
        void writeDoesNotPersistCursor() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            assertDoesNotThrow(() -> storage.writeEventLogDataAsync(items).get());
            // Cursor persistence is decoupled from the data write and owned by the exporter
            // watermark, so a write must never persist the cursor itself.
            verify(cursorStorage, never()).savePositionAsync(any(EventLogPosition.class));
            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
        }

        @Test
        @DisplayName("saveEventLogPositionAsync surfaces a cursor save failure without tripping the breaker")
        void saveEventLogPositionAsyncSurfacesCursorFailure() {
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.failedFuture(
                            new VictoriaLogsStorageException("Disk full")));

            storage = createTestStorage();

            CompletableFuture<Void> result = storage.saveEventLogPositionAsync(
                    new EventLogPosition("test.lgp", 100L, 10L, 1L));
            assertThrows(Exception.class, result::get);
            // Cursor persistence is not gated by the circuit breaker.
            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
        }

        @Test
        @DisplayName("Should not record circuit breaker failure when only cursor save fails")
        void shouldNotRecordCircuitBreakerFailureOnCursorError() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.failedFuture(
                            new VictoriaLogsStorageException("Permission denied")));

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            for (int i = 0; i < 10; i++) {
                assertDoesNotThrow(() -> storage.writeEventLogDataAsync(items).get());
            }

            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
        }
    }

    @Nested
    @DisplayName("Rate Limiting Tests")
    class RateLimitingTests {

        @Test
        @DisplayName("Should retry with backoff on HTTP 429 response")
        void shouldRetryOnHttp429Response() throws Exception {
            AtomicInteger callCount = new AtomicInteger(0);

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(_ -> {
                        int count = callCount.incrementAndGet();
                        HttpResponse<String> resp = mock(HttpResponse.class);
                        when(resp.statusCode()).thenReturn(count == 1 ? 429 : 200);
                        return CompletableFuture.completedFuture(resp);
                    });
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = createTestStorageWithRetries(2);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            CompletableFuture<Void> result = storage.writeEventLogDataAsync(items);
            result.get();

            verify(httpClient, times(2)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
            verify(cursorStorage, never()).savePositionAsync(any(EventLogPosition.class)); // cursor is persisted by the exporter watermark, not by write
        }

        @Test
        @DisplayName("Should fail after max retries on persistent HTTP 429")
        void shouldFailAfterMaxRetriesOn429() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(429);

            storage = createTestStorageWithRetries(0);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(items).get());

            assertInstanceOf(VictoriaLogsStorageException.class, ex.getCause());
            verify(metrics, never()).recordLostItems(anyString(), anyInt());
            verify(metrics, never()).recordLostItems(anyString(), anyString(), anyInt());
        }

        @Test
        @DisplayName("Should retry on HTTP 503 Service Unavailable")
        void shouldRetryOnHttp503Response() throws Exception {
            AtomicInteger callCount = new AtomicInteger(0);

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(_ -> {
                        int count = callCount.incrementAndGet();
                        HttpResponse<String> resp = mock(HttpResponse.class);
                        when(resp.statusCode()).thenReturn(count == 1 ? 503 : 200);
                        return CompletableFuture.completedFuture(resp);
                    });
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = createTestStorageWithRetries(2);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            CompletableFuture<Void> result = storage.writeEventLogDataAsync(items);
            result.get();

            verify(httpClient, times(2)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        }
    }

    @Nested
    @DisplayName("Circuit Breaker Tests")
    class CircuitBreakerTests {

        @Test
        @DisplayName("Circuit breaker should start in CLOSED state")
        void circuitBreakerShouldStartClosed() {
            storage = createTestStorage();
            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
        }

        @Test
        @DisplayName("Circuit breaker should open after repeated failures")
        void circuitBreakerShouldOpenAfterFailures() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection failed")));

            storage = createTestStorageWithRetries(0);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            triggerCircuitBreakerOpen(storage, items);

            assertEquals(CircuitBreaker.State.OPEN, storage.getCircuitBreakerState());
        }

        @Test
        @DisplayName("Should reject writes when circuit breaker is open")
        void shouldRejectWritesWhenCircuitBreakerOpen() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection failed")));

            storage = createTestStorageWithRetries(0);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            triggerCircuitBreakerOpen(storage, items);

            assertEquals(CircuitBreaker.State.OPEN, storage.getCircuitBreakerState());

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(items).get());

            assertInstanceOf(CircuitBreakerOpenException.class, ex.getCause());
        }

        @Test
        @DisplayName("Circuit breaker should record success and remain closed")
        void circuitBreakerShouldRecordSuccessAndRemainClosed() throws Exception {
            stubSuccessfulHttpResponse();

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
        }
    }

    @Nested
    @DisplayName("Authentication Tests")
    class AuthenticationTests {

        @Test
        @DisplayName("Should add Basic authentication header")
        void shouldAddBasicAuthHeader() throws Exception {
            VictoriaLogsNode basicNode = new VictoriaLogsNode(
                    "http://localhost:9428",
                    AuthenticationType.BASIC,
                    null, "testuser", "testpass", null, null
            );
            settings.setNodes(List.of(basicNode));
            stubSuccessfulHttpResponse();

            storage = new VictoriaLogsStorage(settings, cursorStorage, null, metrics, httpClient, basicNode);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            String authHeader = capturedRequest.headers().firstValue("Authorization").orElse("");

            assertTrue(authHeader.startsWith("Basic "));
            String expectedCredentials = Base64.getEncoder()
                    .encodeToString("testuser:testpass".getBytes(StandardCharsets.UTF_8));
            assertEquals("Basic " + expectedCredentials, authHeader);
        }

        @Test
        @DisplayName("Should add Bearer authentication header")
        void shouldAddBearerAuthHeader() throws Exception {
            VictoriaLogsNode bearerNode = new VictoriaLogsNode(
                    "http://localhost:9428",
                    AuthenticationType.BEARER,
                    "my-secret-token", null, null, null, null
            );
            settings.setNodes(List.of(bearerNode));
            stubSuccessfulHttpResponse();

            storage = new VictoriaLogsStorage(settings, cursorStorage, null, metrics, httpClient, bearerNode);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            String authHeader = capturedRequest.headers().firstValue("Authorization").orElse("");

            assertEquals("Bearer my-secret-token", authHeader);
        }

        @Test
        @DisplayName("Should not add authentication header for NONE type")
        void shouldNotAddAuthHeaderForNoneType() throws Exception {
            stubSuccessfulHttpResponse();

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            assertFalse(capturedRequest.headers().firstValue("Authorization").isPresent());
        }
    }

    @Nested
    @DisplayName("Compression Tests")
    class CompressionTests {

        @Test
        @DisplayName("Should send with GZIP compression and Content-Encoding header")
        void shouldSendWithGzipCompression() throws Exception {
            settings.setGzipEnabled(true);
            stubSuccessfulHttpResponse();

            storage = new VictoriaLogsStorage(settings, cursorStorage, null, metrics, httpClient, node);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            String contentEncoding = capturedRequest.headers().firstValue("Content-Encoding").orElse("");
            assertEquals("gzip", contentEncoding);
        }

        @Test
        @DisplayName("Should send without Content-Encoding header when GZIP disabled")
        void shouldSendWithoutCompressionWhenDisabled() throws Exception {
            settings.setGzipEnabled(false);
            stubSuccessfulHttpResponse();

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            assertFalse(capturedRequest.headers().firstValue("Content-Encoding").isPresent());
        }
    }

    @Nested
    @DisplayName("Multi-Tenancy Tests")
    class MultiTenancyTests {

        @Test
        @DisplayName("Should add AccountID and ProjectID headers")
        void shouldAddTenantHeaders() throws Exception {
            VictoriaLogsNode tenantNode = new VictoriaLogsNode(
                    "http://localhost:9428",
                    AuthenticationType.NONE,
                    null, null, null, "42", "7"
            );
            settings.setNodes(List.of(tenantNode));
            settings.setAccountId("42");
            settings.setProjectId("7");
            stubSuccessfulHttpResponse();

            storage = new VictoriaLogsStorage(settings, cursorStorage, null, metrics, httpClient, tenantNode);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            String accountIdHeader = capturedRequest.headers().firstValue("AccountID").orElse("");
            String projectIdHeader = capturedRequest.headers().firstValue("ProjectID").orElse("");
            assertEquals("42", accountIdHeader);
            assertEquals("7", projectIdHeader);
        }

        @Test
        @DisplayName("Should not add tenant headers when not configured")
        void shouldNotAddTenantHeadersWhenEmpty() throws Exception {
            stubSuccessfulHttpResponse();

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            assertFalse(capturedRequest.headers().firstValue("AccountID").isPresent());
            assertFalse(capturedRequest.headers().firstValue("ProjectID").isPresent());
        }
    }

    @Nested
    @DisplayName("VictoriaLogs Endpoint Tests")
    class EndpointTests {

        @Test
        @DisplayName("Should POST to /insert/jsonline endpoint")
        void shouldPostToInsertJsonlineEndpoint() throws Exception {
            stubSuccessfulHttpResponse();

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            assertTrue(capturedRequest.uri().toString().contains("/insert/jsonline"));
            assertEquals("POST", capturedRequest.method());
        }

        @Test
        @DisplayName("Should set Content-Type to application/stream+json")
        void shouldSetCorrectContentType() throws Exception {
            stubSuccessfulHttpResponse();

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            HttpRequest capturedRequest = captureHttpRequest();
            String contentType = capturedRequest.headers().firstValue("Content-Type").orElse("");
            assertEquals("application/stream+json", contentType);
        }
    }

    @Nested
    @DisplayName("Query Params Tests")
    class QueryParamsTests {

        @Test
        @DisplayName("Should include _msg_field, _time_field, _stream_fields in URI when configured")
        void shouldIncludeQueryParamsInUri() throws Exception {
            settings.setMsgField("_msg");
            settings.setTimeField("_time");
            settings.setStreamFields("database,application");
            stubSuccessfulHttpResponse();

            storage = new VictoriaLogsStorage(settings, cursorStorage, null, metrics, httpClient, node);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            String uri = captureHttpRequest().uri().toString();
            assertTrue(uri.contains("_msg_field=_msg"), "URI should contain _msg_field param: " + uri);
            assertTrue(uri.contains("_time_field=_time"), "URI should contain _time_field param: " + uri);
            assertTrue(uri.contains("_stream_fields=database%2Capplication"), "URI should contain _stream_fields param: " + uri);
        }

        @Test
        @DisplayName("Should not include query params when fields are empty")
        void shouldNotIncludeQueryParamsWhenEmpty() throws Exception {
            stubSuccessfulHttpResponse();

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            String uri = captureHttpRequest().uri().toString();
            assertFalse(uri.contains("?"), "URI should not contain query params: " + uri);
        }
    }

    @Nested
    @DisplayName("HttpClient Resource Leak Tests")
    class HttpClientResourceLeakTests {

        @Mock
        private HttpClient reconnectClient;

        @Mock
        private HttpResponse<String> healthCheckResponse;

        private VictoriaLogsStorageSettings connectSettings;

        @BeforeEach
        void setUpResourceLeakTests() {
            connectSettings = new VictoriaLogsStorageSettings();
            connectSettings.setNodes(List.of(node));
            connectSettings.setRetryBaseDelayMs(1);
            connectSettings.setMaxRetryTimeout(Duration.ofMillis(10));
            connectSettings.setGzipEnabled(false);
            connectSettings.setDatabaseName("testdb");
        }

        class HealthCheckTestStorage extends VictoriaLogsStorage {
            private final HttpClient mockHttpClient;

            HealthCheckTestStorage(VictoriaLogsStorageSettings settings, HttpClient mockClient, ExportMetrics m) {
                super(settings, cursorStorage, null, m, null, null);
                this.mockHttpClient = mockClient;
            }

            @Override
            HttpClient createHttpClient(VictoriaLogsNode node) {
                return mockHttpClient;
            }
        }

        @Test
        @DisplayName("Should close HttpClient when health check returns HTTP >= 500")
        void shouldCloseHttpClientOnServerError() throws Exception {
            when(reconnectClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(healthCheckResponse);
            when(healthCheckResponse.statusCode()).thenReturn(500);

            try (VictoriaLogsStorage testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                ExecutionException ex = assertThrows(ExecutionException.class,
                        () -> testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get());
                assertInstanceOf(VictoriaLogsStorageException.class, ex.getCause());

                verify(reconnectClient, atLeast(1)).close();
            }
        }

        @Test
        @DisplayName("Should close HttpClient when health check throws exception")
        void shouldCloseHttpClientOnHealthCheckException() throws Exception {
            when(reconnectClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenThrow(new IOException("Connection refused"));

            try (VictoriaLogsStorage testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                ExecutionException ex = assertThrows(ExecutionException.class,
                        () -> testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get());
                assertInstanceOf(VictoriaLogsStorageException.class, ex.getCause());

                verify(reconnectClient, atLeast(1)).close();
            }
        }

        @Test
        @DisplayName("Should not close HttpClient when health check succeeds")
        void shouldNotCloseHttpClientOnSuccessfulConnect() throws Exception {
            when(reconnectClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(healthCheckResponse);
            when(healthCheckResponse.statusCode()).thenReturn(200);
            when(reconnectClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            try (VictoriaLogsStorage testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get();

                verify(reconnectClient, never()).close();
            }
        }
    }

    private void stubSuccessfulHttpResponse() {
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(httpResponse));
        when(httpResponse.statusCode()).thenReturn(200);
        when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
    }

    private HttpRequest captureHttpRequest() {
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));
        return requestCaptor.getValue();
    }

    private void triggerCircuitBreakerOpen(VictoriaLogsStorage target, List<EventLogItem> items) {
        for (int i = 0; i < 5; i++) {
            try {
                target.writeEventLogDataAsync(items).get();
                fail("Expected exception on iteration " + i);
            } catch (ExecutionException e) {
                assertInstanceOf(VictoriaLogsStorageException.class, e.getCause(),
                        "Expected VictoriaLogsStorageException on iteration " + i);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                fail("Interrupted");
            }
        }
    }

    @Test
    void asyncClientErrorOnForeignThreadCarriesSessionMdc() {
        when(httpResponse.statusCode()).thenReturn(400);
        when(httpResponse.body()).thenReturn("invalid json");

        try (var foreignPool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(_ -> CompletableFuture.supplyAsync(() -> httpResponse, foreignPool));

            storage = createTestStorage();
            var ctx = new ExportContext("exp-vl", "db_vl", null, StorageType.VICTORIALOGS);

            try (CapturedLog log = CapturedLog.of(VictoriaLogsStorage.class)) {
                MdcContextManager.runWithContext(ctx, () -> {
                    CompletableFuture<Void> result = storage.writeEventLogDataAsync(List.of(createTestEvent(1L)));
                    assertTrue(result.isCompletedExceptionally());
                });

                List<ILoggingEvent> errors = log.events(Level.ERROR, "Non-retryable client error 400");
                assertEquals(1, errors.size());
                assertEquals("exp-vl", errors.getFirst().getMDCPropertyMap().get(MdcContextManager.KEY_EXPORTER_ID));
                assertEquals("db_vl", errors.getFirst().getMDCPropertyMap().get(MdcContextManager.KEY_DATABASE_NAME));
                assertEquals("victorialogs", errors.getFirst().getMDCPropertyMap().get(MdcContextManager.KEY_STORAGE_TYPE));
            }
        }
    }

    private VictoriaLogsStorage createTestStorage() {
        return new VictoriaLogsStorage(settings, cursorStorage, null, metrics, httpClient, node);
    }

    private VictoriaLogsStorage createTestStorageWithRetries(int retries) {
        VictoriaLogsStorageSettings retrySettings = new VictoriaLogsStorageSettings();
        retrySettings.setNodes(List.of(node));
        retrySettings.setMaximumRetries(retries);
        retrySettings.setMaxRetryTimeout(Duration.ofMillis(100));
        retrySettings.setBatchTimeout(Duration.ofSeconds(30));
        retrySettings.setGzipEnabled(false);
        retrySettings.setDatabaseName("testdb");
        return new VictoriaLogsStorage(retrySettings, cursorStorage, null, metrics, httpClient, node);
    }

    private EventLogItem createTestEvent(long id) {
        return TestDataGenerator.builder()
                .fileName("24010100.lgp")
                .endPosition(1000L + id)
                .lgfEndPosition(100L)
                .id(id)
                .dateTime(LocalDateTime.of(2024, 1, 1, 10, 0))
                .transactionStatus(TransactionStatus.NONE)
                .userUuid("user-uuid")
                .user("TestUser")
                .computer("TestComputer")
                .application("1CV8")
                .connection(1L)
                .event("_$Data$_.Post")
                .severity(Severity.INFORMATION)
                .comment("Test comment")
                .metadataUuid("metadata-uuid")
                .metadata("Document.TestDoc")
                .data("{}")
                .dataPresentation("Test data presentation")
                .server("TestServer")
                .mainPort(1541)
                .session(12345L)
                .build();
    }
}
