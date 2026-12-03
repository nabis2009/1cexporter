package com.onec.log.exporter.logstash;

import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.helpers.NOPLogger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LogstashStorageTest {

    @TempDir
    Path tempDir;

    @Mock
    private ExportMetrics metrics;

    @Mock(strictness = Mock.Strictness.LENIENT)
    private LogstashCursorStorage cursorStorage;

    private LogstashStorageSettings settings;
    private LogstashNode node;
    private LogstashStorage storage;

    @BeforeEach
    void setUp() {
        node = LogstashNode.builder()
                .host("localhost:5044")
                .build();

        settings = new LogstashStorageSettings();
        settings.setNodes(List.of(node));
        settings.setIndex("eventlog");
        settings.setSeparation("");
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(5));
        settings.setBatchTimeout(Duration.ofSeconds(30));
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
        LogstashStorageSettings emptySettings = new LogstashStorageSettings();
        emptySettings.setNodes(List.of());
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(IllegalArgumentException.class, () ->
                new LogstashStorage(emptySettings, cursorPath));
    }

    @Test
    void shouldThrowWhenNodeHostIsBlank() {
        LogstashNode blankNode = LogstashNode.builder()
                .host("")
                .build();
        settings.setNodes(List.of(blankNode));
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(IllegalArgumentException.class, () ->
                new LogstashStorage(settings, cursorPath));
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
        when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        storage = createTestStorage();
        List<EventLogItem> items = List.of(createTestEvent(1L));

        CompletableFuture<Void> result = storage.writeEventLogDataAsync(items);
        result.get();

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

    /**
     * A cursor flush that fails reaches the persister as a failed save, not as a cursor on disk: the
     * flush used to log and return, and the save completed normally (#138). Pointing the cursor at a
     * directory makes the write fail deterministically.
     */
    @Test
    void saveEventLogPositionFailsWhenTheCursorFlushFails() throws IOException {
        Path unwritable = tempDir.resolve("cursor-as-directory");
        Files.createDirectory(unwritable);
        storage = new LogstashStorage(settings,
                new LogstashCursorStorage(unwritable, NOPLogger.NOP_LOGGER, null, 1, 1L, 3600),
                null, metrics, createMockConnection(new ByteArrayOutputStream()));
        EventLogPosition pos = new EventLogPosition("test.lgp", 100L, 10L, 1L);

        var thrown = assertThrows(ExecutionException.class,
                () -> storage.saveEventLogPositionAsync(pos).get(5, TimeUnit.SECONDS));
        assertInstanceOf(LogstashStorageException.class, thrown.getCause());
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
    void close_shouldBeIdempotent() {
        storage = createTestStorage();

        assertDoesNotThrow(() -> {
            storage.close();
            storage.close();
            storage.close();
        });
    }

    @Test
    void writeEventLogDataAsync_afterClose_shouldReturnFailedFuture() {
        storage = createTestStorage();
        storage.close();

        List<EventLogItem> items = List.of(createTestEvent(1L));
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertInstanceOf(LogstashStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("closed"));
    }

    @Test
    void shouldThrowWhenSettingsIsNull() {
        Path cursorPath = tempDir.resolve("cursor.json");

        assertThrows(NullPointerException.class, () ->
                new LogstashStorage(null, cursorPath));
    }

    @Test
    void shouldThrowWhenCursorPathIsNull() {
        assertThrows(NullPointerException.class, () ->
                new LogstashStorage(settings, null));
    }

    @Test
    void serializeEvent_shouldContainMetadataIndex() throws Exception {
        storage = createTestStorage();

        byte[] json = storage.serializeEvent(createTestEvent(1L), "eventlog-all".getBytes(StandardCharsets.UTF_8));
        String jsonStr = new String(json, StandardCharsets.UTF_8);

        assertTrue(jsonStr.contains("\"@metadata\""));
        assertTrue(jsonStr.contains("\"index\":\"eventlog-all\""));
    }

    @Test
    void shouldWriteJsonLinesFormat() throws Exception {
        var outputBuffer = new ByteArrayOutputStream();

        when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        storage = createTestStorageWithOutputStream(outputBuffer);
        List<EventLogItem> items = List.of(createTestEvent(1L));

        storage.writeEventLogDataAsync(items).get();

        String written = outputBuffer.toString(StandardCharsets.UTF_8);
        assertTrue(written.contains("\"@metadata\""));
        assertTrue(written.endsWith("\n"));

        verify(cursorStorage, never()).savePositionAsync(any(EventLogPosition.class)); // cursor is persisted by the exporter watermark, not by write
    }

    @Test
    @DisplayName("Retry exhaustion fails the batch without accounting it as lost")
    void retryExhaustionDoesNotRecordLostItems() {
        // The storage must never own the outcome: whatever it throws, FallbackEventLogWriter
        // spills the batch and the replay delivers it. Counting here
        // would produce a false events.lost in exactly the RPO-safe configuration.
        settings.setMaximumRetries(0); // no reconnect/backoff — fail on the first attempt
        storage = createTestStorageWithOutputStream(new FailingOutputStream());

        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> storage.writeEventLogDataAsync(List.of(createTestEvent(1L))).get());

        assertInstanceOf(LogstashStorageException.class, thrown.getCause());
        verify(metrics, never()).recordLostItems(anyString(), anyInt());
        verify(metrics, never()).recordLostItems(anyString(), anyString(), anyInt());
    }

    /** Fails every write, so the send path exhausts its retries deterministically. */
    private static final class FailingOutputStream extends OutputStream {
        @Override
        public void write(int b) throws IOException {
            throw new IOException("simulated socket failure");
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("simulated socket failure");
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
    }

    private LogstashStorage createTestStorage() {
        var outputBuffer = new ByteArrayOutputStream();
        return createTestStorageWithOutputStream(outputBuffer);
    }

    private LogstashStorage createTestStorageWithOutputStream(OutputStream outputStream) {
        return new LogstashStorage(settings, cursorStorage, null, metrics,
                createMockConnection(outputStream));
    }

    private LogstashStorage.LogstashConnection createMockConnection(OutputStream outputStream) {
        Socket mockSocket = mock(Socket.class);
        return new LogstashStorage.LogstashConnection(mockSocket, outputStream, node);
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
