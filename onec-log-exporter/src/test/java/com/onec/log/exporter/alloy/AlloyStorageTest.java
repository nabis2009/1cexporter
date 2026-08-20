package com.onec.log.exporter.alloy;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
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
class AlloyStorageTest {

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

    private AlloyStorageSettings settings;
    private AlloyNode node;
    private AlloyStorage storage;

    @BeforeEach
    void setUp() {
        node = new AlloyNode(
                "http://localhost:4318",
                AuthenticationType.NONE,
                null, null, null
        );

        settings = new AlloyStorageSettings();
        settings.setNodes(List.of(node));
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(5));
        settings.setBatchTimeout(Duration.ofSeconds(30));
        settings.setGzipEnabled(false);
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
        AlloyStorageSettings emptySettings = new AlloyStorageSettings();
        emptySettings.setNodes(List.of());
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(IllegalArgumentException.class, () ->
                new AlloyStorage(emptySettings, cursorPath));
    }

    @Test
    void shouldThrowWhenNodeHostIsBlank() {
        AlloyNode blankNode = new AlloyNode("", AuthenticationType.NONE,
                null, null, null);
        settings.setNodes(List.of(blankNode));
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(IllegalArgumentException.class, () ->
                new AlloyStorage(settings, cursorPath));
    }

    @Test
    void shouldThrowWhenSettingsIsNull() {
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(NullPointerException.class, () ->
                new AlloyStorage(null, cursorPath));
    }

    @Test
    void shouldThrowWhenCursorPathIsNull() {
        assertThrows(NullPointerException.class, () ->
                new AlloyStorage(settings, null));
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
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(httpResponse));
        when(httpResponse.statusCode()).thenReturn(200);
        when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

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
        assertInstanceOf(AlloyStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("closed"));
    }

    @Test
    void shouldFailAfterMaxRetriesWithoutRecordingLostItems() {
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection failed")));

        storage = createTestStorageWithZeroRetries();
        List<EventLogItem> items = List.of(createTestEvent(1L));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> storage.writeEventLogDataAsync(items).get());

        assertInstanceOf(AlloyStorageException.class, ex.getCause());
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
            // Cursor persistence is decoupled from the data write and owned by the exporter watermark.
            verify(cursorStorage, never()).savePositionAsync(any(EventLogPosition.class));
            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
        }

        @Test
        @DisplayName("saveEventLogPositionAsync surfaces a cursor save failure without tripping the breaker")
        void saveEventLogPositionAsyncSurfacesCursorFailure() {
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.failedFuture(new AlloyStorageException("Disk full")));

            storage = createTestStorage();

            CompletableFuture<Void> result = storage.saveEventLogPositionAsync(
                    new EventLogPosition("test.lgp", 100L, 10L, 1L));
            assertThrows(Exception.class, result::get);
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
                            new AlloyStorageException("Permission denied")));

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

            storage = createTestStorageWithZeroRetries();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(items).get());

            assertInstanceOf(AlloyStorageException.class, ex.getCause());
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
        void circuitBreakerShouldOpenAfterFailures() throws InterruptedException {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection failed")));

            storage = createTestStorageWithZeroRetries();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            for (int i = 0; i < 5; i++) {
                try {
                    storage.writeEventLogDataAsync(items).get();
                    fail("Expected exception on iteration " + i);
                } catch (ExecutionException e) {
                    assertInstanceOf(AlloyStorageException.class, e.getCause(),
                            "Expected AlloyStorageException on iteration " + i);
                }
            }

            assertEquals(CircuitBreaker.State.OPEN, storage.getCircuitBreakerState());
        }

        @Test
        @DisplayName("Should reject writes when circuit breaker is open")
        void shouldRejectWritesWhenCircuitBreakerOpen() throws Exception {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection failed")));

            storage = createTestStorageWithZeroRetries();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            for (int i = 0; i < 5; i++) {
                try {
                    storage.writeEventLogDataAsync(items).get();
                    fail("Expected exception on iteration " + i);
                } catch (ExecutionException e) {
                    assertInstanceOf(AlloyStorageException.class, e.getCause(),
                            "Expected AlloyStorageException on iteration " + i);
                }
            }

            assertEquals(CircuitBreaker.State.OPEN, storage.getCircuitBreakerState());

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(items).get());

            assertInstanceOf(CircuitBreakerOpenException.class, ex.getCause());
        }

        @Test
        @DisplayName("Circuit breaker should record success and remain closed")
        void circuitBreakerShouldRecordSuccessAndRemainClosed() throws Exception {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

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
            AlloyNode basicNode = new AlloyNode(
                    "http://localhost:4318",
                    AuthenticationType.BASIC,
                    null, "testuser", "testpass"
            );
            settings.setNodes(List.of(basicNode));

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new AlloyStorage(settings, cursorStorage, null, metrics, httpClient, basicNode);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String authHeader = capturedRequest.headers().firstValue("Authorization").orElse("");

            assertTrue(authHeader.startsWith("Basic "));
            String expectedCredentials = Base64.getEncoder()
                    .encodeToString("testuser:testpass".getBytes(StandardCharsets.UTF_8));
            assertEquals("Basic " + expectedCredentials, authHeader);
        }

        @Test
        @DisplayName("Should add Bearer authentication header")
        void shouldAddBearerAuthHeader() throws Exception {
            AlloyNode bearerNode = new AlloyNode(
                    "http://localhost:4318",
                    AuthenticationType.BEARER,
                    "my-secret-token", null, null
            );
            settings.setNodes(List.of(bearerNode));

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new AlloyStorage(settings, cursorStorage, null, metrics, httpClient, bearerNode);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String authHeader = capturedRequest.headers().firstValue("Authorization").orElse("");

            assertEquals("Bearer my-secret-token", authHeader);
        }

        @Test
        @DisplayName("Should not add authentication header for NONE type")
        void shouldNotAddAuthHeaderForNoneType() throws Exception {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            assertFalse(capturedRequest.headers().firstValue("Authorization").isPresent());
        }

        @Test
        @DisplayName("Should handle null credentials gracefully for Basic auth")
        void shouldHandleNullCredentialsForBasicAuth() throws Exception {
            AlloyNode basicNodeNullCreds = new AlloyNode(
                    "http://localhost:4318",
                    AuthenticationType.BASIC,
                    null, null, null
            );
            settings.setNodes(List.of(basicNodeNullCreds));

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new AlloyStorage(settings, cursorStorage, null, metrics, httpClient, basicNodeNullCreds);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String authHeader = capturedRequest.headers().firstValue("Authorization").orElse("");

            assertTrue(authHeader.startsWith("Basic "));
            String expectedCredentials = Base64.getEncoder()
                    .encodeToString(":".getBytes(StandardCharsets.UTF_8));
            assertEquals("Basic " + expectedCredentials, authHeader);
        }
    }

    @Nested
    @DisplayName("Compression Tests")
    class CompressionTests {

        @Test
        @DisplayName("Should send with GZIP compression and Content-Encoding header")
        void shouldSendWithGzipCompression() throws Exception {
            settings.setGzipEnabled(true);

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new AlloyStorage(settings, cursorStorage, null, metrics, httpClient, node);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String contentEncoding = capturedRequest.headers().firstValue("Content-Encoding").orElse("");
            assertEquals("gzip", contentEncoding);
        }

        @Test
        @DisplayName("Should send without Content-Encoding header when GZIP is disabled")
        void shouldSendWithoutCompressionWhenGzipDisabled() throws Exception {
            settings.setGzipEnabled(false);

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            assertFalse(capturedRequest.headers().firstValue("Content-Encoding").isPresent());
        }
    }

    @Nested
    @DisplayName("Alloy Endpoint Tests")
    class AlloyEndpointTests {

        @Test
        @DisplayName("Should POST to OTLP logs endpoint /v1/logs")
        void shouldPostToOtlpLogsEndpoint() throws Exception {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            assertTrue(capturedRequest.uri().toString().endsWith("/v1/logs"));
            assertEquals("POST", capturedRequest.method());
        }

        @Test
        @DisplayName("Should send Content-Type application/x-protobuf")
        void shouldSendProtobufContentType() throws Exception {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String contentType = capturedRequest.headers().firstValue("Content-Type").orElse("");
            assertEquals("application/x-protobuf", contentType);
        }
    }

    @Nested
    @DisplayName("HttpClient Resource Leak Tests")
    class HttpClientResourceLeakTests {

        @Mock
        private HttpClient reconnectClient;

        @Mock
        private HttpResponse<String> healthCheckResponse;

        private AlloyStorageSettings connectSettings;

        @BeforeEach
        void setUpResourceLeakTests() {
            connectSettings = new AlloyStorageSettings();
            connectSettings.setNodes(List.of(node));
            connectSettings.setRetryBaseDelayMs(1);
            connectSettings.setMaxRetryTimeout(Duration.ofMillis(10));
            connectSettings.setGzipEnabled(false);
        }

        class HealthCheckTestStorage extends AlloyStorage {
            private final HttpClient mockHttpClient;

            HealthCheckTestStorage(AlloyStorageSettings settings, HttpClient mockClient, ExportMetrics m) {
                super(settings, cursorStorage, null, m, null, null);
                this.mockHttpClient = mockClient;
            }

            @Override
            HttpClient createHttpClient(AlloyNode node) {
                return mockHttpClient;
            }
        }

        @Test
        @DisplayName("Should close HttpClient when health check returns HTTP >= 500")
        void shouldCloseHttpClientOnServerError() throws Exception {
            when(reconnectClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(healthCheckResponse);
            when(healthCheckResponse.statusCode()).thenReturn(500);

            try (AlloyStorage testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                ExecutionException ex = assertThrows(ExecutionException.class,
                        () -> testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get());
                assertInstanceOf(AlloyStorageException.class, ex.getCause());

                verify(reconnectClient, atLeast(1)).close();
            }
        }

        @Test
        @DisplayName("Should close HttpClient when health check throws exception")
        void shouldCloseHttpClientOnHealthCheckException() throws Exception {
            when(reconnectClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenThrow(new IOException("Connection refused"));

            try (AlloyStorage testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                ExecutionException ex = assertThrows(ExecutionException.class,
                        () -> testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get());
                assertInstanceOf(AlloyStorageException.class, ex.getCause());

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

            try (AlloyStorage testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get();

                verify(reconnectClient, never()).close();
            }
        }
    }

    private AlloyStorage createTestStorage() {
        return new AlloyStorage(settings, cursorStorage, null, metrics, httpClient, node);
    }

    private AlloyStorage createTestStorageWithZeroRetries() {
        AlloyStorageSettings zeroRetrySettings = new AlloyStorageSettings();
        zeroRetrySettings.setNodes(List.of(node));
        zeroRetrySettings.setMaximumRetries(0);
        zeroRetrySettings.setMaxRetryTimeout(Duration.ofMillis(100));
        zeroRetrySettings.setGzipEnabled(false);
        return new AlloyStorage(zeroRetrySettings, cursorStorage, null, metrics, httpClient, node);
    }

    private AlloyStorage createTestStorageWithRetries(int retries) {
        AlloyStorageSettings retrySettings = new AlloyStorageSettings();
        retrySettings.setNodes(List.of(node));
        retrySettings.setMaximumRetries(retries);
        retrySettings.setMaxRetryTimeout(Duration.ofMillis(100));
        retrySettings.setBatchTimeout(Duration.ofSeconds(30));
        retrySettings.setGzipEnabled(false);
        return new AlloyStorage(retrySettings, cursorStorage, null, metrics, httpClient, node);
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
