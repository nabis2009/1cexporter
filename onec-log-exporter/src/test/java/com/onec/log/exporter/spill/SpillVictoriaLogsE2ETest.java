package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorage;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorageSettings;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Spill→replay E2E for VictoriaLogs (HTTP storage family, Track A A6b — see {@code docs/design/spill-rpo.md}
 * §11). While VictoriaLogs is unreachable the batches spill durably to disk; once it recovers, the replay
 * service drains the spill into the real backend (proved by {@code pendingFileCount()==0}, since a file is
 * deleted only after a successful write) and all events become queryable.
 */
@Testcontainers
class SpillVictoriaLogsE2ETest {

    private static final Logger LOGGER = LoggerFactory.getLogger(SpillVictoriaLogsE2ETest.class);
    private static final int VICTORIALOGS_HTTP_PORT = 9428;
    private static final String DESTINATION = "victorialogs";

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> victoriaLogsContainer = new GenericContainer<>(TestContainerImages.victorialogs())
            .withExposedPorts(VICTORIALOGS_HTTP_PORT)
            .withCommand("-retentionPeriod=10y")
            .waitingFor(Wait.forHttp("/health").forPort(VICTORIALOGS_HTTP_PORT).forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(1)));

    @TempDir
    Path tempDir;

    private String url;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        url = "http://" + victoriaLogsContainer.getHost() + ":"
                + victoriaLogsContainer.getMappedPort(VICTORIALOGS_HTTP_PORT);
        metrics = new ExportMetrics(new SimpleMeterRegistry());
    }

    @Test
    @Timeout(180)
    void replaysSpilledItemsToVictoriaLogsAfterRecovery() throws Exception {
        String marker = "spillmark" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Path spillDir = tempDir.resolve("spill");
        int batches = 3;
        int perBatch = 4;

        // Phase 1 — VictoriaLogs unreachable: spill the batches.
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

        // Phase 2 — VictoriaLogs healthy: replay drains the spill into the real backend.
        Path cursorFile = tempDir.resolve("cursor.json");
        try (var realStorage = createStorage(cursorFile);
             var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, realStorage,
                     () -> CircuitBreaker.State.CLOSED, 60, DESTINATION, metrics)) {
            assertEquals(batches, spillWriter.getPendingFileCount(), "spill must survive into recovery run");
            replayService.replayPending();
            await().atMost(15, SECONDS).pollInterval(100, MILLISECONDS)
                    .until(() -> spillWriter.getPendingFileCount() == 0);
        }

        // Phase 3 — every spilled event is queryable in VictoriaLogs.
        int total = batches * perBatch;
        await().atMost(2, TimeUnit.MINUTES).pollInterval(2, SECONDS).until(() -> {
            String body = query("*");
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

    private VictoriaLogsStorage createStorage(Path cursorFile) {
        VictoriaLogsNode node = new VictoriaLogsNode(url, AuthenticationType.NONE,
                null, null, null, null, null);
        node.setSslVerificationEnabled(false);
        VictoriaLogsStorageSettings settings = new VictoriaLogsStorageSettings();
        settings.setNodes(List.of(node));
        settings.setDatabaseName("spill-vl-test");
        settings.setGzipEnabled(false);
        settings.setMaximumRetries(3);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        settings.setBatchTimeout(Duration.ofSeconds(60));
        return new VictoriaLogsStorage(settings, cursorFile);
    }

    private String query(String query) {
        try (HttpClient client = HttpClient.newHttpClient()) {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url + "/select/logsql/query?query=" + encoded + "&start=2020-01-01T00:00:00Z"))
                    .GET()
                    .timeout(Duration.ofSeconds(10))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.body();
        } catch (Exception e) {
            LOGGER.debug("VictoriaLogs query failed: {}", e.getMessage());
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
            return CompletableFuture.failedFuture(new RetryExhaustedException("VictoriaLogs unreachable"));
        }

        @Override
        public void close() {
            // no-op
        }
    }
}
