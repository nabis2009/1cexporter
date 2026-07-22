package com.onec.log.exporter.logstash;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("LogstashStorage — concurrent writes under virtual threads")
class LogstashStorageConcurrentTest {

    @Mock
    private com.onec.log.exporter.metrics.ExportMetrics metrics;

    @Mock(strictness = Mock.Strictness.LENIENT)
    private LogstashCursorStorage cursorStorage;

    private LogstashStorageSettings settings;
    private LogstashNode node;
    private LogstashStorage storage;

    @BeforeEach
    void setUp() {
        node = LogstashNode.builder().host("localhost:5044").build();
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
        }
    }

    /**
     * Проверяет, что writeLock корректно сериализует записи между
     * конкурентными virtual threads. Non-thread-safe OutputStream
     * обнаруживает overlap, если бы блокировка не работала.
     */
    @Test
    @DisplayName("Параллельные writeEventLogDataAsync под virtual threads без ошибок и без overlap")
    void concurrentWrites_shouldBeSerialized() throws Exception {
        when(cursorStorage.savePositionAsync(any(EventLogPosition.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        OverlapDetectingOutputStream detector = new OverlapDetectingOutputStream();
        Socket mockSocket = mock(Socket.class);
        storage = new LogstashStorage(settings, cursorStorage, null, metrics,
                new LogstashStorage.LogstashConnection(mockSocket, detector, node));

        int parallelism = 100;
        List<CompletableFuture<Void>> futures = new ArrayList<>(parallelism);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < parallelism; i++) {
                long id = i;
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        storage.writeEventLogDataAsync(List.of(createEvent(id))).get();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }, executor));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get();
        }

        assertEquals(0, detector.overlapCount.get(),
                "Concurrent writes must not interleave: writeLock must serialize them");
        assertTrue(detector.totalWrites.get() >= parallelism,
                "Every event should produce at least one write call");
    }

    private EventLogItem createEvent(long id) {
        return TestDataGenerator.builder()
                .fileName("24010100.lgp")
                .endPosition(1000L + id)
                .lgfEndPosition(100L)
                .id(id)
                .dateTime(LocalDateTime.of(2024, 1, 1, 10, 0))
                .transactionStatus(TransactionStatus.NONE)
                .userUuid("user-uuid")
                .user("U" + id)
                .computer("C")
                .application("1CV8")
                .connection(1L)
                .event("_$Data$_.Post")
                .severity(Severity.INFORMATION)
                .comment("")
                .metadataUuid("")
                .metadata("")
                .data("{}")
                .dataPresentation("")
                .server("")
                .mainPort(0)
                .session(0L)
                .build();
    }

    /**
     * OutputStream, который фиксирует перекрытие вызовов write()/flush()
     * между потоками. Если блокировка не работает, счётчик {@code overlapCount}
     * будет > 0.
     */
    private static final class OverlapDetectingOutputStream extends OutputStream {
        private final AtomicInteger concurrent = new AtomicInteger(0);
        private final AtomicInteger overlapCount = new AtomicInteger(0);
        private final AtomicInteger totalWrites = new AtomicInteger(0);

        @Override
        public void write(int b) {
            enter();
            try {
                Thread.onSpinWait();
            } finally {
                leave();
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            enter();
            try {
                Thread.onSpinWait();
            } finally {
                leave();
            }
        }

        @Override
        public void flush() {
            enter();
            try {
                Thread.onSpinWait();
            } finally {
                leave();
            }
        }

        private void enter() {
            int active = concurrent.incrementAndGet();
            totalWrites.incrementAndGet();
            if (active > 1) {
                overlapCount.incrementAndGet();
            }
        }

        private void leave() {
            concurrent.decrementAndGet();
        }
    }
}
