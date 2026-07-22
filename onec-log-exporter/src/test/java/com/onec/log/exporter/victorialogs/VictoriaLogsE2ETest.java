package com.onec.log.exporter.victorialogs;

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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class VictoriaLogsE2ETest {

    private static final Logger logger = LoggerFactory.getLogger(VictoriaLogsE2ETest.class);
    private static final int VICTORIALOGS_HTTP_PORT = 9428;

    @TempDir
    static Path tempDir;

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> victoriaLogsContainer = new GenericContainer<>(TestContainerImages.victorialogs())
            .withExposedPorts(VICTORIALOGS_HTTP_PORT)
            .withCommand("-retentionPeriod=10y")
            .waitingFor(
                    Wait.forHttp("/health")
                            .forPort(VICTORIALOGS_HTTP_PORT)
                            .forStatusCode(200)
                            .withStartupTimeout(Duration.ofMinutes(1))
            )
            .withLogConsumer(new Slf4jLogConsumer(logger).withPrefix("victorialogs"));

    private static String victoriaLogsUrl;

    @BeforeAll
    static void setUp() {
        String host = victoriaLogsContainer.getHost();
        int port = victoriaLogsContainer.getMappedPort(VICTORIALOGS_HTTP_PORT);
        victoriaLogsUrl = "http://" + host + ":" + port;
        logger.info("VictoriaLogs available at: {}", victoriaLogsUrl);
    }

    @Test
    void shouldWriteEventsToVictoriaLogs() {
        Path cursorFile = tempDir.resolve("cursor-single.json");

        try (VictoriaLogsStorage storage = createStorage("test-eventlog", cursorFile)) {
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

            logger.info("Event written successfully to VictoriaLogs");

            await()
                    .atMost(2, TimeUnit.MINUTES)
                    .pollInterval(1, TimeUnit.SECONDS)
                    .until(() -> {
                        String response = queryVictoriaLogs("*");
                        return response != null && response.contains("Test User");
                    });
        }
    }

    @Test
    void shouldWriteMultipleEventsToVictoriaLogs() {
        Path cursorFile = tempDir.resolve("cursor-batch.json");

        try (VictoriaLogsStorage storage = createStorage("test-eventlog-batch", cursorFile)) {
            List<EventLogItem> items = TestDataGenerator.generateBatch(5);

            storage.writeEventLogDataAsync(items).join();

            logger.info("Batch of {} events written to VictoriaLogs", items.size());

            await()
                    .atMost(2, TimeUnit.MINUTES)
                    .pollInterval(1, TimeUnit.SECONDS)
                    .until(() -> {
                        String response = queryVictoriaLogs("*");
                        if (response == null || response.isEmpty()) return false;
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

        try (VictoriaLogsStorage storage = createStorage("test-cursor", cursorFile)) {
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

    private VictoriaLogsStorage createStorage(String dbName, Path cursorFile) {
        VictoriaLogsNode node = new VictoriaLogsNode(
                victoriaLogsUrl,
                AuthenticationType.NONE,
                null, null, null, null, null
        );
        node.setSslVerificationEnabled(false);

        VictoriaLogsStorageSettings settings = new VictoriaLogsStorageSettings();
        settings.setNodes(List.of(node));
        settings.setDatabaseName(dbName);
        settings.setGzipEnabled(false);
        settings.setMaximumRetries(3);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        settings.setBatchTimeout(Duration.ofSeconds(60));

        return new VictoriaLogsStorage(settings, cursorFile);
    }

    private String queryVictoriaLogs(String query) {
        try (HttpClient client = HttpClient.newHttpClient()) {
            String encodedQuery = java.net.URLEncoder.encode(query, java.nio.charset.StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(victoriaLogsUrl + "/select/logsql/query?query=" + encodedQuery + "&start=2020-01-01T00:00:00Z"))
                    .GET()
                    .timeout(Duration.ofSeconds(10))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.body();
        } catch (Exception e) {
            logger.debug("VictoriaLogs query failed: {}", e.getMessage());
            return null;
        }
    }
}
