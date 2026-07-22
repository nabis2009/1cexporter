package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.logstash.LogstashStorageSettings;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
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
 * Spill→replay E2E for Logstash (HTTP/TCP storage family, Track A A6b — see {@code docs/design/spill-rpo.md}
 * §11). While Logstash is unreachable the batches spill durably to disk; once it recovers, the replay
 * service drains the spill into the real backend (proved by {@code pendingFileCount()==0}) and all events
 * appear in the Logstash file output.
 */
@Testcontainers
class SpillLogstashE2ETest {

    private static final int LOGSTASH_TCP_PORT = 5044;
    private static final String DESTINATION = "logstash";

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
            }
            """;

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> logstashContainer = new GenericContainer<>(TestContainerImages.logstash())
            .withExposedPorts(LOGSTASH_TCP_PORT)
            .withEnv("XPACK_MONITORING_ENABLED", "false")
            .withEnv("LOG_LEVEL", "info")
            .withCommand("bash", "-c",
                    "rm -f /usr/share/logstash/pipeline/logstash.conf && /usr/local/bin/docker-entrypoint")
            .withCopyToContainer(Transferable.of(LOGSTASH_PIPELINE_CONFIG.getBytes(StandardCharsets.UTF_8)),
                    "/usr/share/logstash/pipeline/pipeline.conf")
            .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(3)));

    @TempDir
    Path tempDir;

    private String logstashHost;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        logstashHost = logstashContainer.getHost() + ":" + logstashContainer.getMappedPort(LOGSTASH_TCP_PORT);
        metrics = new ExportMetrics(new SimpleMeterRegistry());
    }

    @Test
    @Timeout(300)
    void replaysSpilledItemsToLogstashAfterRecovery() throws Exception {
        String marker = "spillmark" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Path spillDir = tempDir.resolve("spill");
        int batches = 3;
        int perBatch = 4;

        // Phase 1 — Logstash unreachable: spill the batches.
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

        // Phase 2 — Logstash healthy: replay drains the spill into the real backend.
        Path cursorFile = tempDir.resolve("cursor.json");
        try (var realStorage = createStorage(cursorFile);
             var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, realStorage,
                     () -> CircuitBreaker.State.CLOSED, 60, DESTINATION, metrics)) {
            assertEquals(batches, spillWriter.getPendingFileCount(), "spill must survive into recovery run");
            replayService.replayPending();
            await().atMost(20, SECONDS).pollInterval(100, MILLISECONDS)
                    .until(() -> spillWriter.getPendingFileCount() == 0);
        }

        // Phase 3 — every spilled event appears in the Logstash file output.
        int total = batches * perBatch;
        await().atMost(30, SECONDS).pollInterval(1, SECONDS).until(() -> {
            String output = logstashContainer.execInContainer("cat", "/tmp/logstash-output/events.json")
                    .getStdout();
            return output != null && countOccurrences(output, marker) >= total;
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

    private LogstashStorage createStorage(Path cursorFile) {
        LogstashNode node = LogstashNode.builder()
                .host(logstashHost)
                .connectTimeout(Duration.ofSeconds(10))
                .socketTimeout(Duration.ofSeconds(30))
                .build();
        LogstashStorageSettings settings = new LogstashStorageSettings();
        settings.setNodes(List.of(node));
        settings.setIndex("spill-logstash-test");
        settings.setSeparation("");
        settings.setMaximumRetries(3);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        settings.setBatchTimeout(Duration.ofSeconds(60));
        return new LogstashStorage(settings, cursorFile);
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
            return CompletableFuture.failedFuture(new RetryExhaustedException("Logstash unreachable"));
        }

        @Override
        public void close() {
            // no-op
        }
    }
}
