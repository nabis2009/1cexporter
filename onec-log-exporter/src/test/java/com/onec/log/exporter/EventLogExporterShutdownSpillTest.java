package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Graceful shutdown with a queue backlog while the storage is unavailable and spill is active (task 8.5.3).
 *
 * <p>Verifies that on cancellation the exporter drains the remaining backlog into the spill buffer instead
 * of losing it: every read event ends up spilled and {@code onec.log.events.lost} stays at zero.
 */
class EventLogExporterShutdownSpillTest {

    private static final String DESTINATION = "clickhouse";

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
        when(settings.getWritingMaxDop()).thenReturn(1);
        when(settings.getCollectedFactor()).thenReturn(2);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(1);
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(10);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(2);
        when(settings.getIdlePauseMs()).thenReturn(50L);

        when(positionReader.readEventLogPositionAsync())
                .thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
    }

    @Test
    @Timeout(30)
    void shutdownWithBacklogDrainsToSpillWithoutLoss() throws Exception {
        int totalItems = 30;
        AtomicInteger readCount = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int n = readCount.incrementAndGet();
            return n <= totalItems
                    ? TestDataGenerator.builder().id(n).fileName("00000001.lgp")
                        .endPosition(n * 10L).lgfEndPosition(n).build()
                    : null;
        });

        // Storage is permanently down → every batch (steady-state and shutdown-drain) spills.
        EventLogWriter primary = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(primary.writeEventLogDataAsync(any()))
                .thenAnswer(_ -> CompletableFuture.failedFuture(new StorageException("storage down")));
        when(((EventLogPositionWriter) primary).saveEventLogPositionAsync(any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        Path spillDir = tempDir.resolve("spill");
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, primary,
                     () -> CircuitBreaker.State.OPEN, 60, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(primary, spillWriter, replayService, metrics, DESTINATION)) {

            var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = new Thread(() -> {
                try {
                    exporter.start(token);
                } catch (Exception _) {
                    // expected on shutdown
                }
            });
            thread.start();

            // Let a backlog accumulate (items read into the queue faster than the single writer drains
            // while everything spills), then trigger graceful shutdown mid-flight.
            await().atMost(10, SECONDS).until(() -> readCount.get() >= totalItems);
            token.set(true);
            thread.join(15_000);
            exporter.close();

            // Graceful drain must spill the whole backlog — nothing lost.
            assertEquals(totalItems, totalSpilledItems(spillWriter),
                    "every read event must be drained to spill on shutdown");
        }

        assertEquals(0L, (long) registry.find("onec.log.events.lost").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum(),
                "graceful shutdown with spill must not lose events");
    }

    private static int totalSpilledItems(DiskSpillWriter spillWriter) throws IOException {
        int sum = 0;
        for (Path file : spillWriter.listSpillFiles()) {
            sum += spillWriter.read(file).size();
        }
        return sum;
    }

    private static ExportContext context() {
        return new ExportContext("exp-shutdown", "TestDB", "00000001.lgp", StorageType.CLICKHOUSE);
    }
}
