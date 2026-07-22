package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.loki.CompressionType;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Spill→replay E2E for the HTTP storage family, with Loki as the representative (Track A, A6 — see
 * {@code docs/design/spill-rpo.md} §11: the spill path is backend-agnostic, so one representative per
 * transport family proves it; ClickHouse covers JDBC, ES/OS cover bulk, Loki covers HTTP).
 *
 * <p>While Loki is unreachable the batches spill durably to disk; once it recovers, the replay service
 * drains the spill into the real Loki backend and all events become queryable — no data lost.
 */
@Testcontainers
class SpillLokiE2ETest {

    private static final Logger LOGGER = LoggerFactory.getLogger(SpillLokiE2ETest.class);
    private static final int LOKI_HTTP_PORT = 3100;
    private static final String DESTINATION = "loki";

    private static final String LOKI_CONFIG = """
            auth_enabled: false

            server:
              http_listen_port: 3100

            common:
              ring:
                instance_addr: 127.0.0.1
                kvstore:
                  store: inmemory
              replication_factor: 1
              path_prefix: /loki

            limits_config:
              reject_old_samples: false
              reject_old_samples_max_age: 87600h
              creation_grace_period: 87600h
              allow_structured_metadata: true

            schema_config:
              configs:
                - from: 2020-10-24
                  store: tsdb
                  object_store: filesystem
                  schema: v13
                  index:
                    prefix: index_
                    period: 24h

            storage_config:
              filesystem:
                directory: /loki/chunks
            """;

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> lokiContainer = new GenericContainer<>(TestContainerImages.loki())
            .withExposedPorts(LOKI_HTTP_PORT)
            .withCopyToContainer(Transferable.of(LOKI_CONFIG.getBytes(StandardCharsets.UTF_8)),
                    "/loki/local-config.yaml")
            .withCommand("-config.file=/loki/local-config.yaml")
            .waitingFor(Wait.forHttp("/ready").forPort(LOKI_HTTP_PORT).forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(2)));

    @TempDir
    Path tempDir;

    private String lokiUrl;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        lokiUrl = "http://" + lokiContainer.getHost() + ":" + lokiContainer.getMappedPort(LOKI_HTTP_PORT);
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
    }

    @Test
    @Timeout(240)
    void replaysSpilledItemsToLokiAfterRecovery() throws Exception {
        String marker = "spillmark" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Path spillDir = tempDir.resolve("spill");
        int batches = 3;
        int perBatch = 4;

        // Phase 1 — Loki unreachable: spill 3 batches of 4 events.
        var failing = new FailingPrimaryWriter();
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, failing,
                     () -> CircuitBreaker.State.OPEN, 60, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(failing, spillWriter, replayService, metrics, DESTINATION)) {

            for (int b = 0; b < batches; b++) {
                List<EventLogItem> batch = markedBatch(marker, b, perBatch);
                var batchFuture = fallback.writeEventLogDataAsync(batch);
                CompletionException ex = assertThrows(CompletionException.class, batchFuture::join);
                assertInstanceOf(SpilledToBufferException.class, ex.getCause());
            }
            assertEquals(batches, spillWriter.getPendingFileCount());
        }

        // Phase 2 — Loki healthy: replay the spill into the real backend.
        Path cursorFile = tempDir.resolve("cursor.json");
        try (var realLoki = createLokiStorage(cursorFile);
             var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, realLoki,
                     () -> CircuitBreaker.State.CLOSED, 60, DESTINATION, metrics)) {

            assertEquals(batches, spillWriter.getPendingFileCount(),
                    "spill files must survive into the recovery run");
            replayService.replayPending();
            await().atMost(15, SECONDS).pollInterval(100, MILLISECONDS)
                    .until(() -> spillWriter.getPendingFileCount() == 0);
        }

        // Phase 3 — every spilled event is now queryable in Loki.
        int total = batches * perBatch;
        await().atMost(2, java.util.concurrent.TimeUnit.MINUTES).pollInterval(2, SECONDS).until(() -> {
            String body = queryLoki("{job=\"1c-eventlog\"}");
            return body != null && countOccurrences(body, marker) >= total;
        });
    }

    // --- helpers -----------------------------------------------------------------------------------

    private static List<EventLogItem> markedBatch(String marker, int batchIndex, int size) {
        List<EventLogItem> items = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            long id = (long) batchIndex * size + i + 1;
            items.add(TestDataGenerator.builder()
                    .id(id)
                    .dateTime(LocalDateTime.now())
                    .fileName("00000001.lgp")
                    .endPosition(id * 10L)
                    .lgfEndPosition(id)
                    .event(marker + "-" + id)
                    .build());
        }
        return items;
    }

    private LokiStorage createLokiStorage(Path cursorFile) {
        LokiNode node = LokiNode.builder()
                .host(lokiUrl)
                .authenticationType(AuthenticationType.NONE)
                .sslVerificationEnabled(false)
                .connectTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(30))
                .build();
        LokiStorageSettings settings = new LokiStorageSettings();
        settings.setNodes(List.of(node));
        settings.setDatabaseName("spill-loki-test");
        settings.setCompressionType(CompressionType.NONE);
        settings.setMaximumRetries(3);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        settings.setBatchTimeout(Duration.ofSeconds(60));
        return new LokiStorage(settings, cursorFile);
    }

    private String queryLoki(String query) {
        try (HttpClient client = HttpClient.newHttpClient()) {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
            Instant now = Instant.now();
            String start = now.minus(Duration.ofHours(12)).toString();
            String end = now.plus(Duration.ofHours(12)).toString();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(lokiUrl + "/loki/api/v1/query_range?query=" + encoded
                            + "&start=" + start + "&end=" + end + "&limit=1000"))
                    .GET()
                    .timeout(Duration.ofSeconds(10))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.body();
        } catch (Exception e) {
            LOGGER.debug("Loki query failed: {}", e.getMessage());
            return null;
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    /** Primary writer that always fails retryably, forcing FallbackEventLogWriter to spill. */
    private static final class FailingPrimaryWriter implements EventLogWriter {
        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            return CompletableFuture.failedFuture(new RetryExhaustedException("Loki unreachable"));
        }

        @Override
        public void close() {
            // no-op
        }
    }
}
