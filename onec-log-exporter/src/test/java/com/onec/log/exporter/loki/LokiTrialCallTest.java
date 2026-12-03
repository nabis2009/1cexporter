package com.onec.log.exporter.loki;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpilledToBufferException;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.onec.log.exporter.spill.SpillTestSupport.withSpill;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * GitLab #125 на уровне хранилища: пробный вызов, на который Loki ответил 4xx, не оставляет circuit breaker в
 * HALF_OPEN навсегда.
 *
 * <p>4xx кроме 408 и 429 — нейтральный исход: хранилище обслужило запрос и отвергло его, о его состоянии это не
 * говорит ничего. Прежде такая проба тратила разрешение, не давая ни удачи, ни учтённой неудачи, и после неё
 * circuit breaker пропускал меньше вызовов, чем нужно удач для закрытия: следующие записи отвергались и уходили в
 * спилл до конца сессии. Так бывает, когда после сбоя пробу занимает батч, который Loki не примет никогда.
 *
 * <p>Replay декоратора к хранилищу не ходит ({@link com.onec.log.exporter.spill.SpillTestSupport#withSpill}):
 * пробуют только свежие записи теста.
 */
@DisplayName("LokiStorage — пробный вызов с ответом 4xx (#125)")
class LokiTrialCallTest {

    /** Ожидание circuit breaker в настройках хранилища задаётся целыми секундами. */
    private static final int WAIT_SEC = 1;

    private final AtomicInteger pushStatus = new AtomicInteger(500);
    private final AtomicInteger pushRequests = new AtomicInteger();
    private HttpServer server;

    @TempDir
    Path tempDir;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/ready", exchange -> respond(exchange, 200));
        server.createContext("/loki/api/v1/push", exchange -> {
            pushRequests.incrementAndGet();
            respond(exchange, pushStatus.get());
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    @Timeout(60)
    @DisplayName("Проба с ответом 400 возвращается: следующие записи доходят до Loki, circuit breaker закрывается")
    void trialAnsweredWithClientErrorDoesNotStickTheBreaker() throws Exception {
        var metrics = new ExportMetrics(new SimpleMeterRegistry());
        LokiStorage storage = storage(metrics);
        CircuitBreaker breaker = storage.getCircuitBreaker();

        try (FallbackEventLogWriter fallback = withSpill(storage, metrics, tempDir.resolve("spill"), "loki")) {
            assertSpilled(write(fallback, 1), "сбой Loki: батч в спилле");
            assertEquals(CircuitBreaker.State.OPEN, breaker.getState());

            Thread.sleep(Duration.ofSeconds(WAIT_SEC).plusMillis(200)); // NOSONAR - testing time-based transition
            pushStatus.set(400);
            assertSpilled(write(fallback, 2), "проба отвергнута Loki: батч в спилле");
            assertEquals(2, pushRequests.get(), "проба дошла до Loki");
            assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState());

            pushStatus.set(204);
            for (int id = 3; id <= 5; id++) {
                write(fallback, id).get(10, TimeUnit.SECONDS);
            }
            assertEquals(5, pushRequests.get(), "все записи после пробы дошли до Loki");
            assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
        }
    }

    private LokiStorage storage(ExportMetrics metrics) {
        var node = LokiNode.builder()
                .host("http://localhost:" + server.getAddress().getPort())
                .authenticationType(AuthenticationType.NONE)
                .build();
        var settings = new LokiStorageSettings();
        settings.setNodes(List.of(node));
        settings.setBatchTimeout(Duration.ofSeconds(30));
        // Без повторов: каждая запись — ровно один запрос к Loki.
        settings.setMaximumRetries(0);
        settings.setCircuitBreakerFailureThreshold(1);
        settings.setCircuitBreakerWaitDurationSec(WAIT_SEC);
        return new LokiStorage(settings, tempDir.resolve("cursor.json"), mock(Logger.class), metrics);
    }

    private static CompletableFuture<Void> write(FallbackEventLogWriter fallback, int id) {
        EventLogItem item = TestDataGenerator.builder()
                .id(id).fileName("00000001.lgp").endPosition(id).lgfEndPosition(id)
                .dateTime(LocalDateTime.of(2026, 10, 5, 12, 0).plusSeconds(id))
                .build();
        return fallback.writeEventLogDataAsync(List.of(item));
    }

    private static void assertSpilled(CompletableFuture<Void> write, String message) {
        var ex = assertThrows(ExecutionException.class, () -> write.get(10, TimeUnit.SECONDS), message);
        assertInstanceOf(SpilledToBufferException.class, ex.getCause(), message);
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, -1);
        }
    }
}
