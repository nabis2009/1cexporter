package com.onec.log.exporter.alloy;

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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class AlloyE2ETest {

    private static final Logger logger = LoggerFactory.getLogger(AlloyE2ETest.class);
    private static final int OTLP_HTTP_PORT = 4318;
    private static final int HEALTH_PORT = 12345;

    private static final String ALLOY_CONFIG = """
            otelcol.receiver.otlp "default" {
              http {
                endpoint = "0.0.0.0:4318"
              }
              output {
                logs = [otelcol.exporter.debug.default.input]
              }
            }

            otelcol.exporter.debug "default" {
              verbosity = "detailed"
            }
            """;

    @TempDir
    static Path tempDir;

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> alloyContainer = new GenericContainer<>(TestContainerImages.alloy())
            .withExposedPorts(OTLP_HTTP_PORT, HEALTH_PORT)
            .withCopyToContainer(
                    Transferable.of(ALLOY_CONFIG.getBytes(StandardCharsets.UTF_8)),
                    "/etc/alloy/config.alloy"
            )
            .withCommand("run",
                    "--server.http.listen-addr=0.0.0.0:12345",
                    "--stability.level=experimental",
                    "--storage.path=/var/lib/alloy",
                    "/etc/alloy/config.alloy")
            .waitingFor(
                    Wait.forHttp("/-/ready")
                            .forPort(HEALTH_PORT)
                            .forStatusCode(200)
                            .withStartupTimeout(Duration.ofMinutes(2))
            )
            .withLogConsumer(new Slf4jLogConsumer(logger).withPrefix("alloy"));

    private static String alloyUrl;

    @BeforeAll
    static void setUp() {
        String host = alloyContainer.getHost();
        int port = alloyContainer.getMappedPort(OTLP_HTTP_PORT);
        alloyUrl = "http://" + host + ":" + port;
        logger.info("Alloy available at: {}", alloyUrl);
    }

    @Test
    void shouldWriteEventsToAlloy() {
        Path cursorFile = tempDir.resolve("cursor-single.json");

        try (AlloyStorage storage = createStorage("test-eventlog", cursorFile)) {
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

            logger.info("Event written successfully to Alloy");

            await()
                    .atMost(15, TimeUnit.SECONDS)
                    .pollInterval(500, TimeUnit.MILLISECONDS)
                    .until(() -> alloyContainer.getLogs().contains("Body"));
        }
    }

    @Test
    void shouldWriteMultipleEventsToAlloy() {
        Path cursorFile = tempDir.resolve("cursor-batch.json");

        try (AlloyStorage storage = createStorage("test-eventlog-batch", cursorFile)) {
            List<EventLogItem> items = TestDataGenerator.generateBatch(5);

            storage.writeEventLogDataAsync(items).join();

            logger.info("Batch of {} events written to Alloy", items.size());

            await()
                    .atMost(15, TimeUnit.SECONDS)
                    .pollInterval(500, TimeUnit.MILLISECONDS)
                    .until(() -> alloyContainer.getLogs().contains("Body"));
        }
    }

    @Test
    void shouldPersistCursorPosition() throws Exception {
        Path cursorFile = tempDir.resolve("cursor-position.json");

        try (AlloyStorage storage = createStorage("test-cursor", cursorFile)) {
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

    private AlloyStorage createStorage(String dbName, Path cursorFile) {
        AlloyNode node = AlloyNode.builder()
                .host(alloyUrl)
                .authenticationType(AuthenticationType.NONE)
                .sslVerificationEnabled(false)
                .connectTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(30))
                .build();

        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.setNodes(List.of(node));
        settings.setDatabaseName(dbName);
        settings.setGzipEnabled(false);
        settings.setMaximumRetries(3);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        settings.setBatchTimeout(Duration.ofSeconds(60));
        settings.setResourceAttributes(Map.of("service.name", "1cexporter-test"));

        return new AlloyStorage(settings, cursorFile);
    }
}
