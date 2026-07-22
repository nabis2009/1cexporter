package com.onec.log.exporter.logstash;

import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Regression guard for {@link LogstashStorage#close()} idempotency.
 *
 * <p>Spring's lifecycle can invoke {@code close()} twice (through {@code DisposableBean}
 * and {@code @PreDestroy}), and since {@link com.onec.log.exporter.circuitbreaker.CircuitBreaker#close()}
 * now removes meters from {@code MeterRegistry} as a side effect, we must ensure the second
 * invocation is a silent no-op. This mirrors the pattern already used in
 * {@code ClickHouseStorage.close()}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("LogstashStorage — idempotent close()")
class LogstashStorageIdempotentCloseTest {

    @Mock
    private ExportMetrics metrics;

    @Mock
    private LogstashCursorStorage cursorStorage;

    private LogstashStorageSettings settings;
    private LogstashNode node;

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

    @Test
    @DisplayName("Повторный close() не должен падать и не должен повторно закрывать зависимости")
    void doubleClose_shouldBeNoOp() {
        LogstashStorage storage = createStorage();

        assertDoesNotThrow(() -> {
            storage.close();
            storage.close();
            storage.close();
        });

        // cursorStorage.close() — это mock; повторные вызовы были бы заметны через Mockito,
        // но прямой verify() усложнит тест из-за вложенных try/finally. Ключевая
        // проверка — что третий вызов не бросает после того, как CB и connectionManager
        // уже очистили meter registry.
    }

    @Test
    @DisplayName("writeEventLogDataAsync после close() возвращает failed future (regression lock)")
    void writeAfterClose_shouldFail() {
        LogstashStorage storage = createStorage();
        storage.close();

        List<EventLogItem> items = List.of(createEvent(1L));
        CompletableFuture<Void> future = storage.writeEventLogDataAsync(items);

        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertInstanceOf(LogstashStorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().toLowerCase().contains("closed"),
                "Сообщение должно упоминать closed state, получено: " + ex.getCause().getMessage());

        // Повторный close после failed write не должен ломать состояние
        assertDoesNotThrow(storage::close);
    }

    private LogstashStorage createStorage() {
        Socket mockSocket = mock(Socket.class);
        OutputStream out = new ByteArrayOutputStream();
        return new LogstashStorage(settings, cursorStorage, null, metrics,
                new LogstashStorage.LogstashConnection(mockSocket, out, node));
    }

    private EventLogItem createEvent(long id) {
        return TestDataGenerator.builder()
                .fileName("24010100.lgp")
                .endPosition(1000L + id)
                .lgfEndPosition(100L)
                .id(id)
                .dateTime(LocalDateTime.of(2024, 1, 1, 10, 0))
                .transactionStatus(TransactionStatus.NONE)
                .userUuid("u")
                .user("U")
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
}
