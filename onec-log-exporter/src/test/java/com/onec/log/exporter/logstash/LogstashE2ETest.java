package com.onec.log.exporter.logstash;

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
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class LogstashE2ETest {

    private static final Logger logger = LoggerFactory.getLogger(LogstashE2ETest.class);
    private static final int LOGSTASH_TCP_PORT = 5044;

    private static final String LOGSTASH_PIPELINE_CONFIG = """
        input {
          tcp {
            port => 5044
            codec => json_lines
          }
        }

        output {
          file {
            path => "/tmp/logstash-output/events.json"
            codec => json_lines
          }
          stdout {
            codec => rubydebug
          }
        }
        """;

    @TempDir
    static Path tempDir;

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> logstashContainer = new GenericContainer<>(TestContainerImages.logstash())
            .withExposedPorts(LOGSTASH_TCP_PORT)
            .withEnv("XPACK_MONITORING_ENABLED", "false")
            .withEnv("LOG_LEVEL", "info")
            .withCommand("bash", "-c", "rm -f /usr/share/logstash/pipeline/logstash.conf && /usr/local/bin/docker-entrypoint")
            .withCopyToContainer(
                    Transferable.of(LOGSTASH_PIPELINE_CONFIG.getBytes(StandardCharsets.UTF_8)),
                    "/usr/share/logstash/pipeline/pipeline.conf"
            )
            .waitingFor(
                    Wait.forListeningPort()
                            .withStartupTimeout(Duration.ofMinutes(3))
            )
            .withLogConsumer(new Slf4jLogConsumer(logger).withPrefix("logstash"));

    private static String logstashHost;

    @BeforeAll
    static void setUp() {
        String host = logstashContainer.getHost();
        int port = logstashContainer.getMappedPort(LOGSTASH_TCP_PORT);
        logstashHost = host + ":" + port;
        logger.info("Logstash TCP available at: {}", logstashHost);
    }

    @Test
    void shouldWriteEventsToLogstash() throws Exception {
        Path cursorFile = tempDir.resolve("cursor-single.json");

        try (LogstashStorage storage = createStorage("test-eventlog", cursorFile)) {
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

            logger.info("Event written successfully to Logstash via TCP");

            await()
                    .atMost(15, TimeUnit.SECONDS)
                    .pollInterval(500, TimeUnit.MILLISECONDS)
                    .until(() -> {
                        String output = logstashContainer.execInContainer("cat", "/tmp/logstash-output/events.json")
                                .getStdout();
                        return output != null && output.contains("Test User");
                    });

            String outputContent = logstashContainer.execInContainer("cat", "/tmp/logstash-output/events.json")
                    .getStdout();

            logger.info("Logstash output: {}", outputContent);

            assertNotNull(outputContent);
            assertFalse(outputContent.isEmpty());

            assertTrue(outputContent.contains("Test User"), "Expected to find 'Test User' in output");
            assertTrue(outputContent.contains("Test Event"), "Expected to find 'Test Event' in output");
            assertTrue(outputContent.contains("E2E test comment"), "Expected to find 'E2E test comment' in output");
        }
    }

    @Test
    void shouldWriteMultipleEventsToLogstash() {
        Path cursorFile = tempDir.resolve("cursor-batch.json");

        try (LogstashStorage storage = createStorage("test-eventlog-batch", cursorFile)) {
            List<EventLogItem> items = TestDataGenerator.generateBatch(5);

            storage.writeEventLogDataAsync(items).join();

            logger.info("Batch of {} events written to Logstash via TCP", items.size());

            await()
                    .atMost(15, TimeUnit.SECONDS)
                    .pollInterval(500, TimeUnit.MILLISECONDS)
                    .until(() -> {
                        String output = logstashContainer.execInContainer("cat", "/tmp/logstash-output/events.json")
                                .getStdout();
                        if (output == null || output.isEmpty()) return false;
                        long matchCount = items.stream()
                                .filter(item -> output.contains(item.getEvent()))
                                .count();
                        return matchCount == items.size();
                    });
        }
    }

    @Test
    void shouldPersistCursorPosition() throws Exception {
        Path cursorFile = tempDir.resolve("cursor-position.json");

        try (LogstashStorage storage = createStorage("test-cursor", cursorFile)) {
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

    private LogstashStorage createStorage(String index, Path cursorFile) {
        LogstashNode node = LogstashNode.builder()
                .host(logstashHost)
                .connectTimeout(Duration.ofSeconds(10))
                .socketTimeout(Duration.ofSeconds(30))
                .build();

        LogstashStorageSettings settings = new LogstashStorageSettings();
        settings.setNodes(List.of(node));
        settings.setIndex(index);
        settings.setSeparation("");
        settings.setMaximumRetries(3);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        settings.setBatchTimeout(Duration.ofSeconds(60));

        return new LogstashStorage(settings, cursorFile);
    }
}
