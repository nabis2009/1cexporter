package com.onec.log.exporter.opensearch;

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
 * GitLab #76, the OpenSearch half of {@code ElasticSearchCursorProxy404Test}: the two clients
 * synthesize different error types for the same misrouted 404 ({@code http_status_404} against
 * {@code string_error}), and neither is the cluster's {@code index_not_found_exception}.
 */
class OpenSearchCursorProxy404Test {

    private HttpServer server;
    private OpenSearchStorage storage;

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
        OpenSearchStorageSettings settings = new OpenSearchStorageSettings();
        settings.getNodes().add(new OpenSearchNode(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                AuthenticationType.NONE, null, null, null, null));
        settings.setIndex("event-log");
        settings.setCursorIndex(".event-log-cursors");
        settings.setSeparation("M");
        settings.setMaximumRetries(0);
        settings.setMaxRetryTimeout(Duration.ofSeconds(5));
        storage = new OpenSearchStorage(settings, NOPLogger.NOP_LOGGER);

        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> storage.readEventLogPositionAsync().get(20, TimeUnit.SECONDS),
                "A 404 from in front of the cluster must fail the read, not report 'no cursor'");

        assertInstanceOf(OpenSearchStorageException.class, thrown.getCause());
        assertEquals("string_error", storage.errorTypeOf(thrown.getCause().getCause()),
                "The OpenSearch client's synthesized type for a non-cluster 404 has changed; "
                        + "the classification in completeCursorRead is keyed off it");
    }
}
