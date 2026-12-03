package com.onec.log.exporter.loki;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.AbstractCloseDuringRetryPauseTest;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

/**
 * Закрытие во время паузы повтора записи (#123) у HTTP-хранилищ. Loki на тестовом HTTP-сервере: push отвечает
 * 500, и запись идёт на повтор через {@code AbstractHttpStorage#retryWithStrategy}, который сбрасывает клиента и
 * выжидает паузу перед следующей попыткой записи; подключается уже она (#122).
 */
@DisplayName("LokiStorage — закрытие во время паузы повтора записи (#123)")
class LokiCloseDuringRetryPauseTest extends AbstractCloseDuringRetryPauseTest {

    private final AtomicInteger pushRequests = new AtomicInteger();
    private final Logger storageLogger = mock(Logger.class);
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/ready", exchange -> respond(exchange, 200));
        server.createContext("/loki/api/v1/push", exchange -> {
            pushRequests.incrementAndGet();
            respond(exchange, 500);
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Override
    protected LokiStorage storage(ExportMetrics metrics) {
        var node = LokiNode.builder()
                .host("http://localhost:" + server.getAddress().getPort())
                .authenticationType(AuthenticationType.NONE)
                .build();
        var settings = retryOnceAfterLongPause(new LokiStorageSettings());
        settings.setNodes(List.of(node));
        settings.setBatchTimeout(Duration.ofSeconds(30));
        return new LokiStorage(settings, tempDir.resolve("cursor.json"), storageLogger, metrics);
    }

    @Override
    protected void awaitRetryPause() throws InterruptedException {
        // Отправка не удалась: запись сбрасывает клиента и уходит в паузу, а подключается уже следующей
        // попыткой (#122).
        await().atMost(10, TimeUnit.SECONDS).until(() -> pushRequests.get() >= 1);
        // От ответа 500 до паузы осталось только закрыть сброшенного клиента.
        Thread.sleep(500);
    }

    @Override
    protected int sendAttempts() {
        return pushRequests.get();
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, -1);
        }
    }
}
