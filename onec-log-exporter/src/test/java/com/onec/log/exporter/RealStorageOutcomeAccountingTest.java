package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.logstash.LogstashStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.testkit.TestDataGenerator;
import com.onec.log.testkit.TestPorts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Guards the outcome-ownership contract end-to-end with a <em>real</em> storage rather than a mock
 * writer: {@code events.lost} may only be incremented by {@link EventLogExporter} and
 * {@link FallbackEventLogWriter}.
 *
 * <p>This is the only shape of test that catches a regression where someone re-adds
 * {@code metrics.recordLostItems(...)} inside a storage. Assertions built on a mock writer cannot —
 * the storage is not in the call path at all. {@code LostAccountingOwnershipTest} guards the same
 * invariant statically; this one guards it behaviourally.
 *
 * <p>The backend is a closed TCP port, which fails {@code connectIfNeeded} deterministically. A stub
 * that accepts the connection and closes it would not: TCP buffering usually swallows the first write
 * and the RST only surfaces on the second, and the Logstash protocol is fire-and-forget.
 */
class RealStorageOutcomeAccountingTest {

    private static final String DESTINATION = "logstash";
    private static final int TOTAL_ITEMS = 20;

    @TempDir
    Path tempDir;

    private EventLogExporterSettings settings;
    private EventLogPositionReader positionReader;
    private EventLogReader reader;
    private EventLogReaderFactory readerFactory;
    private Logger logger;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        settings = mock(EventLogExporterSettings.class);
        positionReader = mock(EventLogPositionReader.class);
        reader = mock(EventLogReader.class);
        readerFactory = mock(EventLogReaderFactory.class);
        logger = mock(Logger.class);
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);

        when(settings.getLogFolder()).thenReturn(tempDir.toString());
        when(settings.getPortion()).thenReturn(5);
        when(settings.getWritingMaxDop()).thenReturn(2);
        when(settings.getCollectedFactor()).thenReturn(2);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(1);
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(5);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(50L);

        when(positionReader.readEventLogPositionAsync())
                .thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        setupReaderWithIncreasingIds();
    }

    /**
     * Spill enabled: an unreachable backend must produce {@code spilled.exported == N} and
     * {@code lost == 0}. Any accounting left inside the storage shows up here as a non-zero
     * {@code events.lost} in exactly the RPO-safe configuration the spill buffer exists for.
     */
    @Test
    @Timeout(60)
    void realStorageFailureUnderSpillCountsSpilledNotLost() throws Exception {
        Path spillDir = tempDir.resolve("spill");

        try (LogstashStorage storage = closedPortStorage("spill-cursor.json");
             var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             // Circuit breaker pinned OPEN so the replay service never drains the spill: the files
             // must stay on disk for us to count, and a running replay would drag in the unrelated
             // register/replay race (W-3a, issue #24).
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> CircuitBreaker.State.OPEN, 1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {

            runExporter(fallback, () -> totalSpilledItems(spillWriter) == TOTAL_ITEMS);
        }

        assertEquals((long) TOTAL_ITEMS, counterTotal("onec.log.events.spilled.exported"),
                "every undelivered item must be counted as spilled");
        assertEquals(0L, counterTotal("onec.log.events.lost"),
                "nothing is lost — the batches are on the spill disk and will be replayed");
    }

    /**
     * Spill disabled: the same failure must be counted as lost exactly once, by the exporter. Before
     * the ownership fix the storage counted N on every internal retry on top of the exporter's single
     * batch-level increment.
     */
    @Test
    @Timeout(60)
    void realStorageFailureWithoutSpillCountsLostExactlyOnce() throws Exception {
        try (LogstashStorage storage = closedPortStorage("plain-cursor.json")) {
            runExporter(storage, () -> counterTotal("onec.log.events.lost") >= TOTAL_ITEMS);
        }

        assertEquals((long) TOTAL_ITEMS, counterTotal("onec.log.events.lost"),
                "each item must be counted lost exactly once, by the exporter alone");
        assertEquals(0L, counterTotal("onec.log.events.spilled.exported"), "no spill configured");
    }

    /**
     * Regression for issue #37, <b>path B</b> — the one that really loses data: the spill buffer is
     * closed while writer threads are still running, so every batch dies on
     * {@code DiskSpillWriter}'s "already closed" rejection.
     *
     * <p>That rejection is an {@link IllegalStateException}, a {@code RuntimeException}, and it used
     * to escape {@code FallbackEventLogWriter.trySpillToDisk} past both {@code recordLostItems}
     * calls. The exporter did not make up for it either: {@code classifyFailure}'s
     * {@code instanceof FallbackEventLogWriter} branch returned {@code LOST} <em>without</em>
     * counting, on the assumption that the decorator already did. So both counters stayed at zero
     * while {@code LOST} confirmed the watermark and moved the cursor past the batch — the data was
     * gone and no metric said so. Since #126 the decorator counts nothing and the exporter accounts
     * every {@code LOST} batch itself, once the cursor moves past it.
     *
     * <p>This is the case where the buffer is genuinely unavailable, and it stays a loss after issue
     * #38: the buffer here is closed by hand before the first write, so no ordering or drain inside
     * {@code FallbackEventLogWriter.close()} can rescue it. The neighbouring case — a write settling
     * while {@code close()} runs — now ends in a spill instead, see
     * {@code FallbackEventLogWriterTest#closeClosesPrimaryBeforeSpillSoALateFailureStillSpills}.
     */
    @Test
    @Timeout(60)
    void closedSpillBufferCountsLostInsteadOfSilentlyDropping() throws Exception {
        Path spillDir = tempDir.resolve("spill-closed");

        try (LogstashStorage storage = closedPortStorage("closed-spill-cursor.json");
             var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> CircuitBreaker.State.OPEN, 1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {

            // Closed before the first write: the writer threads are alive and keep handing batches to
            // a spill buffer that rejects every one of them.
            spillWriter.close();

            runExporter(fallback, () -> counterTotal("onec.log.events.lost") >= TOTAL_ITEMS);
        }

        assertEquals((long) TOTAL_ITEMS, counterTotal("onec.log.events.lost"),
                "a batch that can be neither written nor spilled must be counted lost exactly once");
        assertEquals(0L, counterTotal("onec.log.events.spilled.exported"),
                "nothing reached the spill disk — the buffer was closed");
    }

    // --- helpers -----------------------------------------------------------------------------------

    /**
     * A storage pointed at a port nobody listens on: {@code connectToAnyNode} throws
     * {@code LogstashStorageException} on the first attempt, so every write fails fast and
     * deterministically.
     */
    private LogstashStorage closedPortStorage(String cursorFile) throws IOException {
        var storageSettings = new LogstashStorageSettings();
        storageSettings.setNodes(List.of(LogstashNode.builder()
                .host("localhost:" + TestPorts.closedPort())
                .build()));
        storageSettings.setIndex("eventlog");
        storageSettings.setSeparation("");
        storageSettings.setMaximumRetries(0);
        storageSettings.setRetryBaseDelayMs(1L);
        storageSettings.setMaxRetryTimeout(Duration.ofSeconds(1));
        storageSettings.setBatchTimeout(Duration.ofSeconds(5));

        return new LogstashStorage(storageSettings, tempDir.resolve(cursorFile), logger, metrics);
    }

    private void runExporter(com.onec.log.core.EventLogWriter writer, Condition done) throws Exception {
        var exporter = new EventLogExporter(settings, writer, positionReader, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected on shutdown.
            }
        });
        thread.start();

        await().atMost(45, SECONDS).until(done::isMet);

        token.set(true);
        thread.join(10_000);
        exporter.close();
    }

    @FunctionalInterface
    private interface Condition {
        boolean isMet() throws Exception;
    }

    private void setupReaderWithIncreasingIds() {
        var readCount = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int count = readCount.incrementAndGet();
            if (count <= TOTAL_ITEMS) {
                return TestDataGenerator.builder()
                        .id(count)
                        .fileName("00000001.lgp")
                        .endPosition(count * 10L)
                        .lgfEndPosition(count)
                        .build();
            }
            return null;
        });
    }

    private static ExportContext context() {
        return new ExportContext("exp-ownership", "TestDB", "00000001.lgp", StorageType.LOGSTASH);
    }

    private static int totalSpilledItems(DiskSpillWriter spillWriter) throws IOException {
        int sum = 0;
        for (Path file : spillWriter.listSpillFiles()) {
            sum += spillWriter.read(file).size();
        }
        return sum;
    }

    /** Sums all counters registered under {@code name}, regardless of tags. */
    private long counterTotal(String name) {
        return (long) registry.find(name).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum();
    }
}
