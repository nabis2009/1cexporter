package com.onec.log.exporter.loki;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.logstash.LogstashStorageException;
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
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LokiStorageTest {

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

    private LokiStorageSettings settings;
    private LokiNode node;
    private LokiStorage storage;

    @BeforeEach
    void setUp() {
        node = LokiNode.builder()
                .host("http://localhost:3100")
                .authenticationType(AuthenticationType.NONE)
                .build();

        settings = new LokiStorageSettings();
        settings.setNodes(List.of(node));
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(5));
        settings.setBatchTimeout(Duration.ofSeconds(30));
        settings.setCompressionType(CompressionType.NONE);
    }

    @AfterEach
    void tearDown() {
        if (storage != null) {
            storage.close();
            storage = null;
        }
    }

    @Test
    void closeIsIdempotent() {
        LokiStorage local = new LokiStorage(settings, cursorStorage, null, metrics, httpClient, node);

        local.close();
        local.close();

        // Гард живёт в AbstractHttpStorage и нужен для ПАРАЛЛЕЛЬНОГО входа:
        // EventLogExporter закрывает writer в отдельном потоке с бюджетом времени и
        // возвращает управление по его исчерпании, поэтому второй закрыватель может
        // войти, пока первый ещё внутри. Без гарда два потока сошлись бы в
        // CircuitBreaker.close(), который итерирует обычный список и следом его чистит.
        verify(cursorStorage, times(1)).close();
    }

    @Test
    void shouldThrowWhenNoNodesConfigured() {
        LokiStorageSettings emptySettings = new LokiStorageSettings();
        emptySettings.setNodes(List.of());
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(IllegalArgumentException.class, () ->
                new LokiStorage(emptySettings, cursorPath));
    }

    @Test
    void shouldThrowWhenNodeHostIsBlank() {
        LokiNode blankNode = LokiNode.builder()
                .host("").authenticationType(AuthenticationType.NONE).build();
        settings.setNodes(List.of(blankNode));
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(IllegalArgumentException.class, () ->
                new LokiStorage(settings, cursorPath));
    }

    @Test
    void shouldThrowWhenSettingsIsNull() {
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(NullPointerException.class, () ->
                new LokiStorage(null, cursorPath));
    }

    @Test
    void shouldThrowWhenCursorPathIsNull() {
        assertThrows(NullPointerException.class, () ->
                new LokiStorage(settings, null));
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
    @SuppressWarnings("unchecked")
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
    @DisplayName("Ack-gating: cursor flush happens only AFTER a successful position save")
    void saveEventLogPositionFlushesOnlyAfterSuccessfulSave() throws Exception {
        when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        storage = createTestStorage();
        EventLogPosition pos = new EventLogPosition("test.lgp", 100L, 10L, 1L);

        storage.saveEventLogPositionAsync(pos).get();

        // The durable cursor must not be flushed before the position save completes successfully.
        var ordered = inOrder(cursorStorage);
        ordered.verify(cursorStorage).savePositionAsync(pos);
        ordered.verify(cursorStorage).flush();
    }

    @Test
    @DisplayName("Ack-gating: a failed position save must NOT flush the cursor")
    void saveEventLogPositionDoesNotFlushWhenSaveFails() {
        when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("disk full")));
        storage = createTestStorage();
        EventLogPosition pos = new EventLogPosition("test.lgp", 100L, 10L, 1L);

        assertThrows(ExecutionException.class, () -> storage.saveEventLogPositionAsync(pos).get());
        verify(cursorStorage, never()).flush();
    }

    /**
     * A cursor flush that fails reaches the persister as a failed save, not as a cursor on disk: the
     * flush used to log and return, and the save completed normally (#138). Pointing the cursor at a
     * directory makes the write fail deterministically.
     */
    @Test
    void saveEventLogPositionFailsWhenTheCursorFlushFails() throws IOException {
        Path unwritable = tempDir.resolve("cursor-as-directory");
        Files.createDirectory(unwritable);
        storage = new LokiStorage(settings,
                new LogstashCursorStorage(unwritable, NOPLogger.NOP_LOGGER, null, 1, 1L, 3600),
                null, metrics, httpClient, node);
        EventLogPosition pos = new EventLogPosition("test.lgp", 100L, 10L, 1L);

        var thrown = assertThrows(ExecutionException.class,
                () -> storage.saveEventLogPositionAsync(pos).get(5, TimeUnit.SECONDS));
        assertInstanceOf(LogstashStorageException.class, thrown.getCause());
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
    @DisplayName("Should handle multiple close calls without error")
    void shouldHandleMultipleCloseCalls() {
        storage = createTestStorage();

        assertDoesNotThrow(() -> {
            storage.close();
            storage.close();
            storage.close();
        });
    }

    @Test
    @DisplayName("Should return failed future when writing after close")
    void shouldReturnFailedFutureWhenWritingAfterClose() {
        storage = createTestStorage();
        storage.close();

        List<EventLogItem> items = List.of(createTestEvent(1L));
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertInstanceOf(LokiStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("closed"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldFailAfterMaxRetriesWithoutRecordingLostItems() {
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection failed")));

        storage = createTestStorageWithZeroRetries();
        List<EventLogItem> items = List.of(createTestEvent(1L));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> storage.writeEventLogDataAsync(items).get());

        assertInstanceOf(LokiStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("Failed to send payload"));

        verify(metrics, never()).recordLostItems(anyString(), anyInt());
        verify(metrics, never()).recordLostItems(anyString(), anyString(), anyInt());
        verify(cursorStorage, never()).savePositionAsync(any(EventLogPosition.class));
    }

    @Nested
    @DisplayName("Cursor Save Failure Tests")
    class CursorSaveFailureTests {

        @Test
        @SuppressWarnings("unchecked")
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
                    .thenReturn(CompletableFuture.failedFuture(new LokiStorageException("Disk full")));

            storage = createTestStorage();

            CompletableFuture<Void> result = storage.saveEventLogPositionAsync(
                    new EventLogPosition("test.lgp", 100L, 10L, 1L));
            assertThrows(Exception.class, result::get);
            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState());
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should not record circuit breaker failure when only cursor save fails")
        void shouldNotRecordCircuitBreakerFailureOnCursorError() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.failedFuture(
                            new LokiStorageException("Permission denied")));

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
        @SuppressWarnings("unchecked")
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
        @SuppressWarnings("unchecked")
        @DisplayName("Should fail after max retries on persistent HTTP 429")
        void shouldFailAfterMaxRetriesOn429() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(429);

            storage = createTestStorageWithZeroRetries();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(items).get());

            assertInstanceOf(LokiStorageException.class, ex.getCause());
            verify(metrics, never()).recordLostItems(anyString(), anyInt());
            verify(metrics, never()).recordLostItems(anyString(), anyString(), anyInt());
        }

        @Test
        @SuppressWarnings("unchecked")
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
        @SuppressWarnings("unchecked")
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
                    assertInstanceOf(LokiStorageException.class, e.getCause(),
                            "Expected LokiStorageException on iteration " + i);
                }
            }

            assertEquals(CircuitBreaker.State.OPEN, storage.getCircuitBreakerState());
        }

        @Test
        @SuppressWarnings("unchecked")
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
                    assertInstanceOf(LokiStorageException.class, e.getCause(),
                            "Expected LokiStorageException on iteration " + i);
                }
            }

            assertEquals(CircuitBreaker.State.OPEN, storage.getCircuitBreakerState());

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(items).get());

            assertInstanceOf(CircuitBreakerOpenException.class, ex.getCause());
        }

        @Test
        @SuppressWarnings("unchecked")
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
    @DisplayName("Non-Retryable Client Error (4xx) Tests")
    class NonRetryableClientErrorTests {

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should fail fast (no retry) on a 4xx client error, even with retries configured")
        void shouldNotRetryOn4xxClientError() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(400);

            storage = createTestStorageWithRetries(3); // retries are available but must NOT be used
            List<EventLogItem> items = List.of(createTestEvent(1L));

            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> storage.writeEventLogDataAsync(items).get());

            assertInstanceOf(LokiStorageException.class, ex.getCause());
            assertFalse(((StorageException) ex.getCause()).isRetryable(),
                    "a 4xx client error must be marked non-retryable");
            verify(httpClient, times(1)).sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState(),
                    "a 4xx client error must not trip the circuit breaker");
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Repeated 4xx errors must not open the circuit breaker")
        void circuitBreakerStaysClosedOnRepeated4xx() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(404);

            storage = createTestStorageWithZeroRetries();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            for (int i = 0; i < 6; i++) { // more than the failure threshold (5)
                ExecutionException ex = assertThrows(ExecutionException.class,
                        () -> storage.writeEventLogDataAsync(items).get());
                assertInstanceOf(LokiStorageException.class, ex.getCause());
            }

            assertEquals(CircuitBreaker.State.CLOSED, storage.getCircuitBreakerState(),
                    "the backend is healthy (client sent bad requests) — breaker must stay closed");
        }
    }

    @Nested
    @DisplayName("Authentication Tests")
    class AuthenticationTests {

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should add Basic authentication header")
        void shouldAddBasicAuthHeader() throws Exception {
            LokiNode basicNode = LokiNode.builder()
                    .host("http://localhost:3100")
                    .authenticationType(AuthenticationType.BASIC)
                    .userName("testuser").password("testpass")
                    .build();
            settings.setNodes(List.of(basicNode));

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new LokiStorage(settings, cursorStorage, null, metrics, httpClient, basicNode);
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
        @SuppressWarnings("unchecked")
        @DisplayName("Should add Bearer authentication header")
        void shouldAddBearerAuthHeader() throws Exception {
            LokiNode bearerNode = LokiNode.builder()
                    .host("http://localhost:3100")
                    .authenticationType(AuthenticationType.BEARER)
                    .bearerToken("my-secret-token")
                    .build();
            settings.setNodes(List.of(bearerNode));

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new LokiStorage(settings, cursorStorage, null, metrics, httpClient, bearerNode);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String authHeader = capturedRequest.headers().firstValue("Authorization").orElse("");

            assertEquals("Bearer my-secret-token", authHeader);
        }

        @Test
        @SuppressWarnings("unchecked")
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
        @SuppressWarnings("unchecked")
        @DisplayName("Should handle null credentials gracefully for Basic auth")
        void shouldHandleNullCredentialsForBasicAuth() throws Exception {
            LokiNode basicNodeNullCreds = LokiNode.builder()
                    .host("http://localhost:3100")
                    .authenticationType(AuthenticationType.BASIC)
                    .build();
            settings.setNodes(List.of(basicNodeNullCreds));

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new LokiStorage(settings, cursorStorage, null, metrics, httpClient, basicNodeNullCreds);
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
        @SuppressWarnings("unchecked")
        @DisplayName("Snappy compression with JSON format falls back to GZIP")
        void shouldSendWithSnappyCompression() throws Exception {
            settings.setCompressionType(CompressionType.SNAPPY);

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new LokiStorage(settings, cursorStorage, null, metrics, httpClient, node);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String contentEncoding = capturedRequest.headers().firstValue("Content-Encoding").orElse("");
            assertEquals("gzip", contentEncoding);
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should send without Content-Encoding header for NONE compression")
        void shouldSendWithoutCompressionForNone() throws Exception {
            settings.setCompressionType(CompressionType.NONE);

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

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should send with GZIP compression and Content-Encoding header")
        void shouldSendWithGzipCompression() throws Exception {
            settings.setCompressionType(CompressionType.GZIP);

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new LokiStorage(settings, cursorStorage, null, metrics, httpClient, node);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String contentEncoding = capturedRequest.headers().firstValue("Content-Encoding").orElse("");
            assertEquals("gzip", contentEncoding);
        }
    }

    @Nested
    @DisplayName("Multi-Tenancy Tests")
    class MultiTenancyTests {

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should add X-Scope-OrgID header when tenantId is set")
        void shouldAddTenantHeader() throws Exception {
            LokiNode tenantNode = LokiNode.builder()
                    .host("http://localhost:3100")
                    .authenticationType(AuthenticationType.NONE)
                    .tenantId("my-tenant")
                    .build();
            settings.setNodes(List.of(tenantNode));

            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = new LokiStorage(settings, cursorStorage, null, metrics, httpClient, tenantNode);
            List<EventLogItem> items = List.of(createTestEvent(1L));

            storage.writeEventLogDataAsync(items).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            HttpRequest capturedRequest = requestCaptor.getValue();
            String tenantHeader = capturedRequest.headers().firstValue("X-Scope-OrgID").orElse("");
            assertEquals("my-tenant", tenantHeader);
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should not add X-Scope-OrgID header when tenantId is empty")
        void shouldNotAddTenantHeaderWhenEmpty() throws Exception {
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
            assertFalse(capturedRequest.headers().firstValue("X-Scope-OrgID").isPresent());
        }
    }

    @Nested
    @DisplayName("Loki Endpoint Tests")
    class LokiEndpointTests {

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should POST to Loki Push API endpoint /loki/api/v1/push")
        void shouldPostToLokiPushApiEndpoint() throws Exception {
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
            assertTrue(capturedRequest.uri().toString().endsWith("/loki/api/v1/push"));
            assertEquals("POST", capturedRequest.method());
        }

        /**
         * Red without the fix in {@code LokiStorage} push-URL construction: the host was concatenated
         * with the API path verbatim, so a trailing slash produced
         * {@code http://localhost:3100//loki/api/v1/push}. Servers usually tolerate the double slash;
         * a reverse proxy matching an exact route answers 404, which is retried until the node dies.
         */
        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should not emit a double slash when the host ends with one")
        void shouldNormalizeHostWithTrailingSlash() throws Exception {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(200);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            LokiNode slashed = LokiNode.builder()
                    .host("http://localhost:3100//")
                    .authenticationType(AuthenticationType.NONE)
                    .build();
            LokiStorageSettings slashedSettings = new LokiStorageSettings();
            slashedSettings.setNodes(List.of(slashed));
            slashedSettings.setMaximumRetries(2);
            slashedSettings.setMaxRetryTimeout(Duration.ofSeconds(5));
            slashedSettings.setBatchTimeout(Duration.ofSeconds(30));
            slashedSettings.setCompressionType(CompressionType.NONE);

            storage = new LokiStorage(slashedSettings, cursorStorage, null, metrics, httpClient, slashed);
            storage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get();

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(httpClient).sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));

            assertEquals("http://localhost:3100/loki/api/v1/push",
                    requestCaptor.getValue().uri().toString());
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should accept HTTP 204 No Content from Loki")
        void shouldAcceptHttp204NoContent() {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(CompletableFuture.completedFuture(httpResponse));
            when(httpResponse.statusCode()).thenReturn(204);
            when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));

            storage = createTestStorage();
            List<EventLogItem> items = List.of(createTestEvent(1L));

            assertDoesNotThrow(() -> storage.writeEventLogDataAsync(items).get());
        }
    }

    @Nested
    @DisplayName("HttpClient Resource Leak Tests")
    class HttpClientResourceLeakTests {

        @Mock
        private HttpClient reconnectClient;

        @Mock
        private HttpResponse<String> healthCheckResponse;

        private LokiStorageSettings connectSettings;

        @BeforeEach
        void setUpResourceLeakTests() {
            connectSettings = new LokiStorageSettings();
            connectSettings.setNodes(List.of(node));
            connectSettings.setRetryBaseDelayMs(1);
            connectSettings.setMaxRetryTimeout(Duration.ofMillis(10));
            connectSettings.setCompressionType(CompressionType.NONE);
        }

        class HealthCheckTestStorage extends LokiStorage {
            private final HttpClient mockHttpClient;

            HealthCheckTestStorage(LokiStorageSettings settings, HttpClient mockClient, ExportMetrics m) {
                super(settings, cursorStorage, null, m, null, null);
                this.mockHttpClient = mockClient;
            }

            @Override
            HttpClient createHttpClient(LokiNode node) {
                return mockHttpClient;
            }
        }

        /**
         * Red without the masking in {@code AbstractHttpStorage.tryConnectToNextNode}: the node host
         * was logged verbatim, so basic-auth credentials embedded in the URL — a supported and
         * documented way to configure Loki/VictoriaLogs — landed in the log in clear text.
         */
        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should not log credentials embedded in the node URL")
        void shouldMaskCredentialsInConnectionLogs() throws Exception {
            when(reconnectClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(healthCheckResponse);
            when(healthCheckResponse.statusCode()).thenReturn(500);

            LokiNode credentialNode = LokiNode.builder()
                    .host("https://admin:topsecret@localhost:3100")
                    .authenticationType(AuthenticationType.NONE)
                    .build();
            LokiStorageSettings credentialSettings = new LokiStorageSettings();
            credentialSettings.setNodes(List.of(credentialNode));
            credentialSettings.setMaximumRetries(0);
            credentialSettings.setMaxRetryTimeout(Duration.ofMillis(100));
            credentialSettings.setBatchTimeout(Duration.ofSeconds(5));
            credentialSettings.setCompressionType(CompressionType.NONE);

            // AbstractHttpStorage falls back to LoggerFactory.getLogger(getClass()), and getClass()
            // here is the test subclass — not LokiStorage.
            ch.qos.logback.classic.Logger storageLogger = (ch.qos.logback.classic.Logger)
                    org.slf4j.LoggerFactory.getLogger(HealthCheckTestStorage.class);
            ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                    new ch.qos.logback.core.read.ListAppender<>();
            appender.start();
            storageLogger.addAppender(appender);
            try (var testStorage = new HealthCheckTestStorage(credentialSettings, reconnectClient, metrics)) {
                assertThrows(ExecutionException.class,
                        () -> testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get());
            } finally {
                storageLogger.detachAppender(appender);
            }

            String logged = appender.list.stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertFalse(logged.contains("topsecret"), "пароль из URL попал в лог: " + logged);
            assertTrue(logged.contains("admin:***@localhost:3100"), "URL должен быть замаскирован: " + logged);
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should close HttpClient when health check returns HTTP >= 500")
        void shouldCloseHttpClientOnServerError() throws Exception {
            when(reconnectClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenReturn(healthCheckResponse);
            when(healthCheckResponse.statusCode()).thenReturn(500);

            try (var testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                ExecutionException ex = assertThrows(ExecutionException.class,
                        () -> testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get());
                assertInstanceOf(LokiStorageException.class, ex.getCause());

                verify(reconnectClient, atLeast(1)).close();
            }
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("Should close HttpClient when health check throws exception")
        void shouldCloseHttpClientOnHealthCheckException() throws Exception {
            when(reconnectClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenThrow(new IOException("Connection refused"));

            try (var testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                ExecutionException ex = assertThrows(ExecutionException.class,
                        () -> testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get());
                assertInstanceOf(LokiStorageException.class, ex.getCause());

                verify(reconnectClient, atLeast(1)).close();
            }
        }

        @Test
        @SuppressWarnings("unchecked")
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

            try (var testStorage = new HealthCheckTestStorage(connectSettings, reconnectClient, metrics)) {
                testStorage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get();

                verify(reconnectClient, never()).close();
            }
        }
    }

    private LokiStorage createTestStorage() {
        return new LokiStorage(settings, cursorStorage, null, metrics, httpClient, node);
    }

    @Test
    @SuppressWarnings("unchecked")
    void asyncResponseAndRetriesOnForeignThreadCarrySessionMdc() {
        when(httpResponse.statusCode()).thenReturn(503);
        when(httpResponse.headers()).thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(), (k, v) -> true));

        try (var foreignPool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(_ -> CompletableFuture.supplyAsync(() -> httpResponse, foreignPool));

            LokiStorageSettings retrySettings = new LokiStorageSettings();
            retrySettings.setNodes(List.of(node));
            retrySettings.setMaximumRetries(1);
            retrySettings.setRetryBaseDelayMs(10);
            retrySettings.setMaxRetryTimeout(Duration.ofMillis(50));
            retrySettings.setCompressionType(CompressionType.NONE);
            storage = new LokiStorage(retrySettings, cursorStorage, null, metrics, httpClient, node);
            var ctx = new ExportContext("exp-loki", "db_loki", null, StorageType.LOKI);

            try (CapturedLog log = CapturedLog.of(LokiStorage.class)) {
                MdcContextManager.runWithContext(ctx, () -> {
                    CompletableFuture<Void> result = storage.writeEventLogDataAsync(List.of(createTestEvent(1L)));
                    assertTrue(result.isCompletedExceptionally());
                });

                List<ILoggingEvent> rateLimited = log.events(Level.WARN, "Rate limited");
                assertEquals(2, rateLimited.size(), "initial attempt + 1 retry");
                for (ILoggingEvent event : rateLimited) {
                    assertEquals("exp-loki", event.getMDCPropertyMap().get(MdcContextManager.KEY_EXPORTER_ID));
                    assertEquals("db_loki", event.getMDCPropertyMap().get(MdcContextManager.KEY_DATABASE_NAME));
                    assertEquals("loki", event.getMDCPropertyMap().get(MdcContextManager.KEY_STORAGE_TYPE));
                }

                List<ILoggingEvent> undelivered = log.events(Level.ERROR, "1 items undelivered after 1 retry attempts");
                assertEquals(1, undelivered.size());
                assertEquals("exp-loki", undelivered.getFirst().getMDCPropertyMap().get(MdcContextManager.KEY_EXPORTER_ID));
                assertEquals("db_loki", undelivered.getFirst().getMDCPropertyMap().get(MdcContextManager.KEY_DATABASE_NAME));
            }
        }
    }

    private LokiStorage createTestStorageWithZeroRetries() {
        LokiStorageSettings zeroRetrySettings = new LokiStorageSettings();
        zeroRetrySettings.setNodes(List.of(node));
        zeroRetrySettings.setMaximumRetries(0);
        zeroRetrySettings.setMaxRetryTimeout(Duration.ofMillis(100));
        zeroRetrySettings.setCompressionType(CompressionType.NONE);
        return new LokiStorage(zeroRetrySettings, cursorStorage, null, metrics, httpClient, node);
    }

    private LokiStorage createTestStorageWithRetries(int retries) {
        LokiStorageSettings retrySettings = new LokiStorageSettings();
        retrySettings.setNodes(List.of(node));
        retrySettings.setMaximumRetries(retries);
        retrySettings.setMaxRetryTimeout(Duration.ofMillis(100));
        retrySettings.setBatchTimeout(Duration.ofSeconds(30));
        retrySettings.setCompressionType(CompressionType.NONE);
        return new LokiStorage(retrySettings, cursorStorage, null, metrics, httpClient, node);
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
