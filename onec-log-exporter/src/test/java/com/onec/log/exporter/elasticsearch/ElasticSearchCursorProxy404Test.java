package com.onec.log.exporter.elasticsearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * GitLab #76: a 404 that comes from in front of the cluster must not read as "there is no cursor".
 *
 * <p>The stub answers the connection ping like a healthy endpoint and every other route with a JSON
 * 404 — the shape of a reverse proxy or API gateway that does not know the cursor index route,
 * which is what a wrong base URL or path prefix produces. The real Elasticsearch client is in the
 * loop deliberately: the classification in {@code AbstractBulkStorage#completeCursorRead} keys off
 * the error type the client synthesizes, so a test that fabricated the exception would not prove
 * the client still spells it that way.
 */
class ElasticSearchCursorProxy404Test {

    private HttpServer server;
    private ElasticSearchStorage storage;

    @BeforeEach
    void startStub() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            boolean isPing = "HEAD".equals(exchange.getRequestMethod())
                    && "/".equals(exchange.getRequestURI().getPath());
            byte[] body = isPing
                    ? new byte[0]
                    : "{\"error\":\"route not found\",\"status\":404}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if (isPing) {
                // The proxy passes "/" through to the cluster, so the client's product check and its
                // connection ping both succeed — only the cursor route is misrouted. Without this the
                // test would prove nothing about the read: connecting would already fail.
                exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
            }
            exchange.sendResponseHeaders(isPing ? 200 : 404, isPing ? -1 : body.length);
            if (!isPing) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopStub() {
        if (storage != null) {
            storage.close();
        }
        server.stop(0);
    }

    @Test
    void aProxy404IsNotMistakenForAnEmptyCursor() {
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.getNodes().add(new ElasticSearchNode(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                AuthenticationType.NONE, null, null, null, null, false));
        settings.setIndex("event-log");
        settings.setCursorIndex(".event-log-cursors");
        settings.setSeparation("M");
        settings.setMaximumRetries(0);
        settings.setMaxRetryTimeout(Duration.ofSeconds(5));
        storage = new ElasticSearchStorage(settings, NOPLogger.NOP_LOGGER);

        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> storage.readEventLogPositionAsync().get(20, TimeUnit.SECONDS),
                "A 404 from in front of the cluster must fail the read, not report 'no cursor'");

        // Not just "it threw": pin what it threw and, below, why. A connect or product-check failure
        // against the stub would also throw, and would prove nothing about the classification.
        assertInstanceOf(ElasticSearchStorageException.class, thrown.getCause());

        // The classification keys off the error type the client synthesizes for a 404 that is not a
        // cluster error. Asserting the observed spelling here is what keeps the sibling unit tests
        // (which hardcode the same string) honest across a client upgrade.
        assertEquals("http_status_404", storage.errorTypeOf(thrown.getCause().getCause()),
                "The Elasticsearch client's synthesized type for a non-cluster 404 has changed; "
                        + "the classification in completeCursorRead is keyed off it");
    }
}
