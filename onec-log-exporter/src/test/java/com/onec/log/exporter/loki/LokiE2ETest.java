package com.onec.log.exporter.loki;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class LokiE2ETest {

    private static final Logger logger = LoggerFactory.getLogger(LokiE2ETest.class);
    private static final int LOKI_HTTP_PORT = 3100;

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

    @TempDir
    static Path tempDir;

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> lokiContainer = new GenericContainer<>(TestContainerImages.loki())
            .withExposedPorts(LOKI_HTTP_PORT)
            .withCopyToContainer(
                    Transferable.of(LOKI_CONFIG.getBytes(StandardCharsets.UTF_8)),
                    "/loki/local-config.yaml"
            )
            .withCommand("-config.file=/loki/local-config.yaml")
            .waitingFor(
                    Wait.forHttp("/ready")
                            .forPort(LOKI_HTTP_PORT)
                            .forStatusCode(200)
                            .withStartupTimeout(Duration.ofMinutes(2))
            )
            .withLogConsumer(new Slf4jLogConsumer(logger).withPrefix("loki"));

    private static String lokiUrl;

    @BeforeAll
    static void setUp() {
        String host = lokiContainer.getHost();
        int port = lokiContainer.getMappedPort(LOKI_HTTP_PORT);
        lokiUrl = "http://" + host + ":" + port;
        logger.info("Loki available at: {}", lokiUrl);
    }

    @Test
    void shouldWriteEventsToLoki() {
        Path cursorFile = tempDir.resolve("cursor-single.json");

        try (LokiStorage storage = createStorage("test-eventlog", cursorFile)) {
            EventLogItem item = TestDataGenerator.builder()
                    .id(1L)
                    .dateTime(LocalDateTime.now())
                    .fileName("test.lgp")
                    .endPosition(100L)
                    .lgfEndPosition(200L)
                    .user("Test User")
                    .event("Test Event")
                    .comment("E2E test comment")
                    .build();

            storage.writeEventLogDataAsync(List.of(item)).join();

            logger.info("Event written successfully to Loki");

            await()
                    .atMost(3, TimeUnit.MINUTES)
                    .pollInterval(2, TimeUnit.SECONDS)
                    .until(() -> {
                        String response = queryLoki("{job=\"1c-eventlog\"}");
                        return response != null && response.contains("Test User");
                    });
        }
    }

    @Test
    void shouldWriteMultipleEventsToLoki() {
        Path cursorFile = tempDir.resolve("cursor-batch.json");

        try (LokiStorage storage = createStorage("test-eventlog-batch", cursorFile)) {
            List<EventLogItem> items = TestDataGenerator.generateBatch(5, LocalDateTime.now());

            storage.writeEventLogDataAsync(items).join();

            logger.info("Batch of {} events written to Loki", items.size());

            await()
                    .atMost(3, TimeUnit.MINUTES)
                    .pollInterval(2, TimeUnit.SECONDS)
                    .until(() -> {
                        String response = queryLoki("{job=\"1c-eventlog\"}");
                        if (response == null) return false;
                        long matchCount = items.stream()
                                .filter(item -> response.contains(item.getEvent()))
                                .count();
                        return matchCount == items.size();
                    });
        }
    }

    @Test
    void shouldPersistCursorPosition() throws Exception {
        Path cursorFile = tempDir.resolve("cursor-position.json");

        try (LokiStorage storage = createStorage("test-cursor", cursorFile)) {
            EventLogItem item = TestDataGenerator.builder()
                    .id(42L)
                    .fileName("cursor-test.lgp")
                    .endPosition(12345L)
                    .lgfEndPosition(678L)
                    .build();

            storage.writeEventLogDataAsync(List.of(item)).join();
            // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
            storage.saveEventLogPositionAsync(new EventLogPosition(item.getFileName(), item.getEndPosition(), item.getLgfEndPosition(), item.getId())).join();

            var position = storage.readEventLogPositionAsync().join();

            assertNotNull(position, "Position should be persisted");
            assertEquals("cursor-test.lgp", position.getFileName());
            assertEquals(12345L, position.getEndPosition());
            assertEquals(678L, position.getLgfEndPosition());
            assertEquals(42L, position.getId());

            assertTrue(Files.exists(cursorFile), "Cursor file should exist");
            String cursorContent = Files.readString(cursorFile);
            assertTrue(cursorContent.contains("cursor-test.lgp"));
            assertTrue(cursorContent.contains("12345"));
        }
    }

    private LokiStorage createStorage(String dbName, Path cursorFile) {
        LokiNode node = LokiNode.builder()
                .host(lokiUrl)
                .authenticationType(AuthenticationType.NONE)
                .sslVerificationEnabled(false)
                .connectTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(30))
                .build();

        LokiStorageSettings settings = new LokiStorageSettings();
        settings.setNodes(List.of(node));
        settings.setDatabaseName(dbName);
        settings.setCompressionType(CompressionType.NONE);
        settings.setMaximumRetries(3);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        settings.setBatchTimeout(Duration.ofSeconds(60));

        return new LokiStorage(settings, cursorFile);
    }

    private String queryLoki(String query) {
        try (HttpClient client = HttpClient.newHttpClient()) {
            String encodedQuery = java.net.URLEncoder.encode(query, StandardCharsets.UTF_8);
            // Use query_range with 24h window around now to handle timezone offset between host and Loki
            var now = java.time.Instant.now();
            String start = now.minus(Duration.ofHours(12)).toString();
            String end = now.plus(Duration.ofHours(12)).toString();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(lokiUrl + "/loki/api/v1/query_range?query=" + encodedQuery
                            + "&start=" + start + "&end=" + end + "&limit=100"))
                    .GET()
                    .timeout(Duration.ofSeconds(10))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.body();
        } catch (Exception e) {
            logger.debug("Loki query failed: {}", e.getMessage());
            return null;
        }
    }
}
