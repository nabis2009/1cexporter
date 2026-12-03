package com.onec.log.exporter.logstash;

import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.testkit.TestDataGenerator;
import com.onec.log.testkit.TestPorts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.onec.log.exporter.spill.SpillTestSupport.assertSpilledWithin;
import static com.onec.log.exporter.spill.SpillTestSupport.withSpill;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * GitLab #122: когда Logstash недоступен, батч уходит в спилл за попытки записи, а не за цикл подключения.
 *
 * <p>Попытка записи — подключиться, если соединения нет, и отправить; неудачная попытка подключения — тоже
 * неудачная попытка записи. Паузы в тесте продовые, см. {@code LokiOutageToSpillTest}.
 *
 * <p>На прежнем коде оба случая красные по времени. Со старта подключение шло циклом из 10 попыток вне
 * повторов записи. Посреди сессии каждая неудачная отправка переподключалась тем же циклом, а его отказ
 * Logstash глотал и шёл на следующий повтор: замер в #122 — 383 с до спилла, три цикла подряд.
 */
@DisplayName("LogstashStorage — время до спилла при недоступном хранилище (#122)")
class LogstashOutageToSpillTest {

    private static final Duration SPILL_WITHIN = Duration.ofSeconds(15);
    private static final String TRYING_TO_CONNECT = "Trying to connect to logstash (TCP) at {}:{}";

    @TempDir
    Path tempDir;

    private final Logger storageLogger = mock(Logger.class);

    @Test
    @Timeout(60)
    @DisplayName("Недоступен со старта: maximum-retries + 1 попыток записи, каждая подключается; батч в спилле за секунды")
    void unreachableFromStartSpillsAfterWriteAttempts() throws Exception {
        var registry = new SimpleMeterRegistry();
        var settings = settings(TestPorts.closedPort());

        try (FallbackEventLogWriter fallback = fallback(settings, registry)) {
            assertSpilledWithin(SPILL_WITHIN, fallback, registry, TestDataGenerator.generateBatch(3));
        }

        verify(storageLogger, times(settings.getMaximumRetries() + 1)).info(eq(TRYING_TO_CONNECT), any(), any());
    }

    @Test
    @Timeout(60)
    @DisplayName("Недоступен посреди сессии: отправка в оборванное соединение и maximum-retries попыток подключения; "
            + "батч в спилле за секунды")
    void unreachableMidSessionSpillsAfterWriteAttempts() throws Exception {
        var registry = new SimpleMeterRegistry();
        LogstashStorageSettings settings;
        try (var listening = new ServerSocket(0)) {
            settings = settings(listening.getLocalPort());
            var acceptance = CompletableFuture.supplyAsync(() -> {
                try {
                    return listening.accept();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            try (FallbackEventLogWriter fallback = fallback(settings, registry)) {
                fallback.writeEventLogDataAsync(TestDataGenerator.generateBatch(3)).get(10, TimeUnit.SECONDS);
                Socket accepted = acceptance.get(10, TimeUnit.SECONDS);

                // Узел обрывает соединение (RST) и перестаёт слушать: следующая отправка падает сразу, а не
                // уходит в буфер ядра, как первая отправка в полуоткрытое соединение.
                accepted.setSoLinger(true, 0);
                accepted.close();
                listening.close();
                Thread.sleep(300);
                clearInvocations(storageLogger);

                assertSpilledWithin(SPILL_WITHIN, fallback, registry, TestDataGenerator.generateBatch(3));
            }
        }

        // Первая попытка записи отправляет в прежнее соединение, остальные подключаются заново.
        verify(storageLogger, times(settings.getMaximumRetries())).info(eq(TRYING_TO_CONNECT), any(), any());
    }

    /** Настройки по умолчанию: паузы продовые, повторов 2, а не 3, как у стартера; узел — {@code localhost:port}. */
    private static LogstashStorageSettings settings(int port) {
        var settings = new LogstashStorageSettings();
        settings.setNodes(List.of(LogstashNode.builder().host("localhost:" + port).build()));
        settings.setIndex("eventlog");
        settings.setSeparation("");
        return settings;
    }

    private FallbackEventLogWriter fallback(LogstashStorageSettings settings, SimpleMeterRegistry registry) {
        var metrics = new ExportMetrics(registry);
        var storage = new LogstashStorage(settings, tempDir.resolve("cursor.json"), storageLogger, metrics);
        return withSpill(storage, metrics, tempDir.resolve("spill"), "logstash");
    }
}
