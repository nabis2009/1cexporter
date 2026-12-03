package com.onec.log.exporter.auth;

import ch.qos.logback.classic.Level;
import com.onec.log.exporter.elasticsearch.ElasticSearchClientFactory;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.opensearch.OpenSearchClientFactory;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.testkit.CapturedLog;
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
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static com.onec.log.exporter.spill.SpillTestSupport.assertSpilledWithin;
import static com.onec.log.exporter.spill.SpillTestSupport.withSpill;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * GitLab #122: когда ES/OS недоступен, батч уходит в спилл за попытки записи, а не за цикл подключения.
 *
 * <p>Попытка записи — подключиться, если клиента нет, и отправить bulk; неудачная попытка подключения — тоже
 * неудачная попытка записи. Паузы в тесте продовые, см. {@code LokiOutageToSpillTest}. Хранилища настоящие, с
 * настоящими клиентами: посреди сессии их обслуживает заглушка, которая отвечает на пинг, проверку шаблона
 * индекса и bulk так, как ждут клиенты.
 *
 * <p>На прежнем коде оба случая красные по времени: подключение шло циклом из 10 попыток с паузами до 30 с,
 * около 150 с, со старта — вне повторов записи, посреди сессии — переподключением, отказ которого обрывал
 * повторы.
 */
@ParameterizedClass
@EnumSource(BulkStorageOutageToSpillTest.Backend.class)
@DisplayName("ES/OS — время до спилла при недоступном хранилище (#122)")
class BulkStorageOutageToSpillTest {

    private static final Duration SPILL_WITHIN = Duration.ofSeconds(15);

    @Parameter
    Backend backend;

    @TempDir
    Path tempDir;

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
        String host = "http://localhost:" + TestPorts.closedPort();

        try (CapturedLog factoryLog = CapturedLog.of(backend.factory);
             FallbackEventLogWriter fallback = fallback(host, registry)) {
            assertSpilledWithin(SPILL_WITHIN, fallback, registry, TestDataGenerator.generateBatch(3));

            assertEquals(defaultMaximumRetries() + 1, connectionAttempts(factoryLog));
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("Недоступен посреди сессии: bulk на прежнем клиенте и maximum-retries попыток подключения; "
            + "батч в спилле за секунды")
    void unreachableMidSessionSpillsAfterWriteAttempts() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", BulkStorageOutageToSpillTest::answerLikeCluster);
        server.start();
        var registry = new SimpleMeterRegistry();
        String host = "http://localhost:" + server.getAddress().getPort();

        try (CapturedLog factoryLog = CapturedLog.of(backend.factory);
             FallbackEventLogWriter fallback = fallback(host, registry)) {
            fallback.writeEventLogDataAsync(TestDataGenerator.generateBatch(3)).get(10, TimeUnit.SECONDS);
            long attemptsBeforeOutage = connectionAttempts(factoryLog);
            server.stop(0);
            server = null;

            assertSpilledWithin(SPILL_WITHIN, fallback, registry, TestDataGenerator.generateBatch(3));

            // Первая попытка записи шлёт bulk прежним клиентом, остальные подключаются заново.
            assertEquals(defaultMaximumRetries(), connectionAttempts(factoryLog) - attemptsBeforeOutage);
        }
    }

    private FallbackEventLogWriter fallback(String host, SimpleMeterRegistry registry) {
        var metrics = new ExportMetrics(registry);
        return withSpill(backend.create(host, metrics), metrics, tempDir.resolve("spill"), backend.name());
    }

    private static int defaultMaximumRetries() {
        return new AbstractStorageSettings() {}.getMaximumRetries();
    }

    /** Попытки подключения к узлу: фабрика пишет каждую в INFO. */
    private static long connectionAttempts(CapturedLog factoryLog) {
        return factoryLog.events(Level.INFO).stream()
                .filter(e -> e.getMessage().equals("{} trying to connect to {}"))
                .count();
    }

    /**
     * Отвечает, как кластер: на пинг и проверку шаблона индекса — 200, на bulk — «принято без ошибок». Заголовок
     * продукта нужен клиенту Elasticsearch, OpenSearch его не смотрит.
     */
    private static void answerLikeCluster(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if ("HEAD".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            byte[] body = (exchange.getRequestURI().getPath().endsWith("/_bulk")
                    ? "{\"took\":1,\"errors\":false,\"items\":[]}"
                    : "{}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    enum Backend {
        ELASTICSEARCH(ElasticSearchClientFactory.class) {
            @Override
            AbstractBulkStorage<?, ?> create(String host, ExportMetrics metrics) {
                var settings = new ElasticSearchStorageSettings();
                settings.setIndex("outage");
                settings.getNodes().add(new ElasticSearchNode(host, AuthenticationType.NONE,
                        null, null, null, null));
                return new ElasticSearchStorage(settings, NOPLogger.NOP_LOGGER, metrics);
            }
        },
        OPENSEARCH(OpenSearchClientFactory.class) {
            @Override
            AbstractBulkStorage<?, ?> create(String host, ExportMetrics metrics) {
                var settings = new OpenSearchStorageSettings();
                settings.setIndex("outage");
                settings.getNodes().add(new OpenSearchNode(host, AuthenticationType.NONE,
                        null, null, null, null));
                return new OpenSearchStorage(settings, NOPLogger.NOP_LOGGER, metrics);
            }
        };

        /** Фабрика клиентов: её логгер пишет попытки подключения. */
        private final Class<?> factory;

        Backend(Class<?> factory) {
            this.factory = factory;
        }

        abstract AbstractBulkStorage<?, ?> create(String host, ExportMetrics metrics);
    }
}
