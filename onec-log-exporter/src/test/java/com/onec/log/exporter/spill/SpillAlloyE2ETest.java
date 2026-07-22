package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.alloy.AlloyStorageSettings;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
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
import java.util.Map;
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
 * Spill→replay E2E for Grafana Alloy / OTLP (HTTP storage family, Track A A6b — see
 * {@code docs/design/spill-rpo.md} §11). While Alloy is unreachable the batches spill durably to disk;
 * once it recovers, the replay service drains the spill into the real backend (proved by
 * {@code pendingFileCount()==0}, since a file is deleted only after a successful OTLP write) and the
 * debug exporter shows the records arrived.
 */
@Testcontainers
class SpillAlloyE2ETest {

    private static final int OTLP_HTTP_PORT = 4318;
    private static final int HEALTH_PORT = 12345;
    private static final String DESTINATION = "alloy";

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

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> alloyContainer = new GenericContainer<>(TestContainerImages.alloy())
            .withExposedPorts(OTLP_HTTP_PORT, HEALTH_PORT)
            .withCopyToContainer(Transferable.of(ALLOY_CONFIG.getBytes(StandardCharsets.UTF_8)),
                    "/etc/alloy/config.alloy")
            .withCommand("run",
                    "--server.http.listen-addr=0.0.0.0:12345",
                    "--stability.level=experimental",
                    "--storage.path=/var/lib/alloy",
                    "/etc/alloy/config.alloy")
            .waitingFor(Wait.forHttp("/-/ready").forPort(HEALTH_PORT).forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(2)));

    @TempDir
    Path tempDir;

    private String alloyUrl;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        alloyUrl = "http://" + alloyContainer.getHost() + ":" + alloyContainer.getMappedPort(OTLP_HTTP_PORT);
        metrics = new ExportMetrics(new SimpleMeterRegistry());
    }

    @Test
    @Timeout(180)
    void replaysSpilledItemsToAlloyAfterRecovery() throws Exception {
        String marker = "spillmark" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Path spillDir = tempDir.resolve("spill");
        int batches = 3;
        int perBatch = 4;

        // Phase 1 — Alloy unreachable: spill the batches.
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

        // Phase 2 — Alloy healthy: replay drains the spill into the real backend (OTLP push succeeds).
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

        // Phase 3 — the OTLP debug exporter shows records arrived (data delivered to the real backend).
        await().atMost(30, SECONDS).pollInterval(500, MILLISECONDS)
                .until(() -> alloyContainer.getLogs().contains("Body"));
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

    private AlloyStorage createStorage(Path cursorFile) {
        AlloyNode node = AlloyNode.builder()
                .host(alloyUrl)
                .authenticationType(AuthenticationType.NONE)
                .sslVerificationEnabled(false)
                .connectTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(30))
                .build();
        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.setNodes(List.of(node));
        settings.setDatabaseName("spill-alloy-test");
        settings.setGzipEnabled(false);
        settings.setMaximumRetries(3);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        settings.setBatchTimeout(Duration.ofSeconds(60));
        settings.setResourceAttributes(Map.of("service.name", "1cexporter-spill-test"));
        return new AlloyStorage(settings, cursorFile);
    }

    /** Primary writer that always fails retryably, forcing FallbackEventLogWriter to spill. */
    private static final class FailingPrimaryWriter implements EventLogWriter {
        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            return CompletableFuture.failedFuture(new RetryExhaustedException("Alloy unreachable"));
        }

        @Override
        public void close() {
            // no-op
        }
    }
}
