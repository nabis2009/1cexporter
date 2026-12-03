package com.onec.log.exporter.alloy;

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
import io.opentelemetry.proto.collector.logs.v1.ExportLogsPartialSuccess;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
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
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.List;
import java.util.Optional;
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
    private HttpResponse<byte[]> httpResponse;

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

    @Nested
    @DisplayName("Request deadline")
    class RequestDeadline {

        /**
         * The point of wiring {@code responseTimeout} in: the resolved value must land on the actual
         * request. Asserting the resolution rule alone would still pass if nobody called it.
         */
        @Test
        void nodeResponseTimeoutBecomesTheRequestDeadline() {
            node.setResponseTimeout(Duration.ofSeconds(9));
            settings.setBatchTimeout(Duration.ofSeconds(120));
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);

            storage = createTestStorage();
            storage.writeEventLogDataAsync(List.of(createTestEvent(1L))).join();

            var captor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(captor.capture(), any(HttpResponse.BodyHandler.class));
            assertEquals(Optional.of(Duration.ofSeconds(9)), captor.getValue().timeout(),
                    "responseTimeout must win over batchTimeout");
        }

        @Test
        void batchTimeoutRemainsTheDeadlineWhenResponseTimeoutIsUnset() {
            settings.setBatchTimeout(Duration.ofSeconds(120));
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);

            storage = createTestStorage();
            storage.writeEventLogDataAsync(List.of(createTestEvent(1L))).join();

            var captor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(captor.capture(), any(HttpResponse.BodyHandler.class));
            assertEquals(Optional.of(Duration.ofSeconds(120)), captor.getValue().timeout(),
                    "an unset responseTimeout must not shorten a raised batchTimeout");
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


    /**
     * OTLP {@code partial_success} handling (issue #32).
     *
     * <p>Before this, a 200 was taken as full success and the response body — requested as a String —
     * was discarded, so records the collector explicitly rejected were invisible.
     *
     * <p>Every case here must still complete the write successfully: OTLP does not say which records
     * were rejected, so failing would replay the accepted ones too, and because these are data
     * rejections the replay would be rejected identically — a spill loop that never drains.
     */
    @Nested
    @DisplayName("OTLP partial_success")
    class PartialSuccess {

        private void respondWith(byte[] body, String contentType) {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            lenient().when(httpResponse.body()).thenReturn(body);
            lenient().when(httpResponse.headers()).thenReturn(contentType == null
                    ? HttpHeaders.of(Map.of(), (_, _) -> true)
                    : HttpHeaders.of(Map.of("Content-Type", List.of(contentType)), (_, _) -> true));
        }

        private void write(int itemCount) throws Exception {
            storage = createTestStorage();
            List<EventLogItem> items = new java.util.ArrayList<>();
            for (long i = 1; i <= itemCount; i++) {
                items.add(createTestEvent(i));
            }
            storage.writeEventLogDataAsync(items).get();
        }

        @Test
        @DisplayName("null body (the shape every pre-existing mock has) is a full success")
        void nullBodyIsSuccess() throws Exception {
            respondWith(null, "application/x-protobuf");

            assertDoesNotThrow(() -> write(1));
            verify(metrics, never()).recordRejected(anyString(), anyInt());
        }

        @Test
        @DisplayName("empty body parses to a default instance with no partial_success")
        void emptyBodyIsSuccess() throws Exception {
            respondWith(new byte[0], "application/x-protobuf");

            assertDoesNotThrow(() -> write(1));
            verify(metrics, never()).recordRejected(anyString(), anyInt());
        }

        @Test
        @DisplayName("response without partial_success is a full success")
        void absentPartialSuccessIsSuccess() throws Exception {
            respondWith(ExportLogsServiceResponse.newBuilder().build().toByteArray(),
                    "application/x-protobuf");

            assertDoesNotThrow(() -> write(2));
            verify(metrics, never()).recordRejected(anyString(), anyInt());
        }

        @Test
        @DisplayName("rejected records are counted, the batch still succeeds")
        void rejectedRecordsAreCounted() throws Exception {
            respondWith(responseWith(3, "3 records had an invalid timestamp"),
                    "application/x-protobuf");

            write(10);

            verify(metrics).recordRejected("alloy", 3);
            // Exactly one attempt: rejections are permanent, retrying would only duplicate the accepted
            // records and be rejected identically again.
            verify(httpClient, times(1))
                    .sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        }

        @Test
        @DisplayName("rejected=0 with an error message is a warning, not a failure")
        void warningOnlyIsNotCounted() throws Exception {
            respondWith(responseWith(0, "field X is deprecated"), "application/x-protobuf");

            assertDoesNotThrow(() -> write(2));
            verify(metrics, never()).recordRejected(anyString(), anyInt());
        }

        @Test
        @DisplayName("a rejected count above the batch size is clamped for the counter")
        void impossibleRejectedCountIsClamped() throws Exception {
            respondWith(responseWith(999, "confused collector"), "application/x-protobuf");

            write(10);

            verify(metrics).recordRejected("alloy", 10);
        }

        @Test
        @DisplayName("a proxy answering 200 with HTML is skipped by the Content-Type gate")
        void htmlBodyIsSkippedNotMisparsed() throws Exception {
            // protobuf would happily read this as unknown fields and report a bogus zero, so the gate —
            // not the catch — is what actually covers this case.
            respondWith("<html>502 Bad Gateway</html>".getBytes(StandardCharsets.UTF_8), "text/html");

            assertDoesNotThrow(() -> write(1));
            verify(metrics, never()).recordRejected(anyString(), anyInt());
        }

        @Test
        @DisplayName("a missing Content-Type is still parsed (allow-by-default)")
        void missingContentTypeIsStillParsed() throws Exception {
            // Collectors routinely omit the header; skipping those would make the whole check a
            // silent no-op.
            respondWith(responseWith(2, "rejected"), null);

            write(5);

            verify(metrics).recordRejected("alloy", 2);
        }

        @Test
        @DisplayName("Content-Type with parameters and the alternate media type are both accepted")
        void contentTypeIsMatchedByRuleNotByEquality() throws Exception {
            respondWith(responseWith(1, "rejected"), "Application/Protobuf; charset=utf-8");

            write(4);

            verify(metrics).recordRejected("alloy", 1);
        }

        @Test
        @DisplayName("an unparseable protobuf body must not fail a write that succeeded")
        void garbageProtobufDoesNotFailTheWrite() throws Exception {
            respondWith(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
                    "application/x-protobuf");

            assertDoesNotThrow(() -> write(1));
            verify(metrics, never()).recordRejected(anyString(), anyInt());
        }

        private byte[] responseWith(long rejected, String message) {
            return ExportLogsServiceResponse.newBuilder()
                    .setPartialSuccess(ExportLogsPartialSuccess.newBuilder()
                            .setRejectedLogRecords(rejected)
                            .setErrorMessage(message)
                            .build())
                    .build()
                    .toByteArray();
        }
    }

    @Nested
    @DisplayName("describeBody")
    class DescribeBody {

        @Test
        void nullAndEmptyRenderAsEmpty() {
            assertEquals("<empty>", AlloyStorage.describeBody(null));
            assertEquals("<empty>", AlloyStorage.describeBody(new byte[0]));
        }

        @Test
        void plainTextIsReturnedAsIs() {
            assertEquals("bad request", AlloyStorage.describeBody("bad request".getBytes(StandardCharsets.UTF_8)));
        }

        @Test
        void cyrillicSurvivesDecoding() {
            String text = "неверный запрос";
            assertEquals(text, AlloyStorage.describeBody(text.getBytes(StandardCharsets.UTF_8)));
        }

        @Test
        void binaryBodyDegradesToHexInsteadOfMojibake() {
            byte[] body = {0x08, (byte) 0x96, 0x01, 0x00, (byte) 0xFF};

            String described = AlloyStorage.describeBody(body);

            assertTrue(described.startsWith("<binary, 5 bytes: "), described);
            assertFalse(described.contains("\uFFFD"), "must not substitute replacement characters");
        }

        @Test
        void longTextIsTruncatedWithTheByteCount() {
            byte[] body = "x".repeat(5000).getBytes(StandardCharsets.UTF_8);

            String described = AlloyStorage.describeBody(body);

            assertTrue(described.endsWith("…(5000 bytes)"), described);
            assertTrue(described.length() < 600, "must not dump the whole body into the log");
        }
    }

    @Test
    void partialSuccessOnForeignThreadCarriesSessionMdcAndRestoresForeignMdc() throws Exception {
        byte[] partialBody = ExportLogsServiceResponse.newBuilder()
                .setPartialSuccess(ExportLogsPartialSuccess.newBuilder()
                        .setRejectedLogRecords(1)
                        .setErrorMessage("bad timestamp")
                        .build())
                .build()
                .toByteArray();
        when(httpResponse.statusCode()).thenReturn(200);
        when(httpResponse.body()).thenReturn(partialBody);
        when(httpResponse.headers()).thenReturn(HttpHeaders.of(
                Map.of("Content-Type", List.of("application/x-protobuf")), (k, v) -> true));

        var foreignMdcAfter = new java.util.concurrent.atomic.AtomicReference<String>();
        try (var foreignPool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            foreignPool.submit(() -> org.slf4j.MDC.put(MdcContextManager.KEY_DATABASE_NAME, "foreign-db")).get();
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(_ -> CompletableFuture.supplyAsync(() -> httpResponse, foreignPool));

            storage = new AlloyStorage(settings, cursorStorage, null, metrics, httpClient, node);
            var ctx = new ExportContext("exp-alloy", "db_alloy", null, StorageType.ALLOY);

            try (CapturedLog log = CapturedLog.of(AlloyStorage.class)) {
                MdcContextManager.runWithContext(ctx,
                        () -> storage.writeEventLogDataAsync(List.of(createTestEvent(1L))).join());

                List<ILoggingEvent> rejected = log.events(Level.ERROR, "Alloy rejected");
                assertEquals(1, rejected.size());
                Map<String, String> mdc = rejected.getFirst().getMDCPropertyMap();
                assertEquals("exp-alloy", mdc.get(MdcContextManager.KEY_EXPORTER_ID));
                assertEquals("db_alloy", mdc.get(MdcContextManager.KEY_DATABASE_NAME));
                assertEquals("alloy", mdc.get(MdcContextManager.KEY_STORAGE_TYPE));
            }

            foreignMdcAfter.set(foreignPool.submit(
                    () -> org.slf4j.MDC.get(MdcContextManager.KEY_DATABASE_NAME)).get());
        }
        assertEquals("foreign-db", foreignMdcAfter.get(), "foreign thread MDC must be restored");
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
