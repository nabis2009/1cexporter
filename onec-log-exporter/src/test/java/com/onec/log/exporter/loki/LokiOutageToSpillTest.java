package com.onec.log.exporter.loki;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.testkit.TestDataGenerator;
import com.onec.log.testkit.TestPorts;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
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
 * GitLab #122: когда Loki недоступен, батч уходит в спилл за попытки записи, а не за цикл подключения.
 *
 * <p>Попытка записи — подключиться, если подключения нет, и отправить; неудачная попытка подключения — тоже
 * неудачная попытка записи. Их {@code maximum-retries + 1}, между ними паузы. Паузы в тесте продовые: сжатые
 * прятали бы, сколько запись держит поток на самом деле. Повторов — умолчание библиотеки, 2, это 1,5–3 с пауз на
 * всё; стартер сервера ставит 3 — 3,5–7 с. {@code SPILL_WITHIN} покрывает оба, а прежний цикл подключения не
 * укладывается в него при любом числе повторов.
 *
 * <p>На прежнем коде оба случая красные по времени: подключение шло циклом из 10 попыток с паузами до
 * {@code max-retry-timeout-sec}, около 113 с до спилла на закрытом порту, а отказ цикла обрывал повторы
 * записи. Число попыток подключения ловит и вариант, где первое подключение стоит вне повторов: запись в
 * недоступное со старта хранилище тогда уходит в спилл сразу, с одной попыткой.
 */
@DisplayName("LokiStorage — время до спилла при недоступном хранилище (#122)")
class LokiOutageToSpillTest {

    private static final Duration SPILL_WITHIN = Duration.ofSeconds(15);
    private static final String TRYING_TO_CONNECT = "Trying to connect to {} at {}";

    @TempDir
    Path tempDir;

    private final Logger storageLogger = mock(Logger.class);
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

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
    @DisplayName("Недоступен посреди сессии: отправка на прежнем подключении и maximum-retries попыток подключения; "
            + "батч в спилле за секунды")
    void unreachableMidSessionSpillsAfterWriteAttempts() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/ready", exchange -> respond(exchange, 200));
        server.createContext("/loki/api/v1/push", exchange -> respond(exchange, 204));
        server.start();
        var registry = new SimpleMeterRegistry();
        var settings = settings(server.getAddress().getPort());

        try (FallbackEventLogWriter fallback = fallback(settings, registry)) {
            fallback.writeEventLogDataAsync(TestDataGenerator.generateBatch(3)).get(10, TimeUnit.SECONDS);
            server.stop(0);
            server = null;
            clearInvocations(storageLogger);

            assertSpilledWithin(SPILL_WITHIN, fallback, registry, TestDataGenerator.generateBatch(3));
        }

        // Первая попытка записи отправляет на прежнем подключении, остальные подключаются заново.
        verify(storageLogger, times(settings.getMaximumRetries())).info(eq(TRYING_TO_CONNECT), any(), any());
    }

    /** Настройки по умолчанию: паузы продовые, повторов 2, а не 3, как у стартера; узел — {@code localhost:port}. */
    private static LokiStorageSettings settings(int port) {
        var settings = new LokiStorageSettings();
        settings.setNodes(List.of(LokiNode.builder()
                .host("http://localhost:" + port)
                .authenticationType(AuthenticationType.NONE)
                .build()));
        return settings;
    }

    private FallbackEventLogWriter fallback(LokiStorageSettings settings, SimpleMeterRegistry registry) {
        var metrics = new ExportMetrics(registry);
        var storage = new LokiStorage(settings, tempDir.resolve("cursor.json"), storageLogger, metrics);
        return withSpill(storage, metrics, tempDir.resolve("spill"), "loki");
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, -1);
        }
    }
}
