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
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Регрессионные тесты #133: прерывание потока записи до попытки записи или между повторами не
 * должно классифицироваться как {@code LOST} и продвигать курсор за недоставленный батч.
 */
@DisplayName("Прерывание потока записи до/между попытками (#133)")
class EventLogExporterInterruptTest {

    private static final String DESTINATION = "clickhouse";
    private static final String WRITE_OBSERVATION = "onec.log.export.write";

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
        when(settings.getCollectedFactor()).thenReturn(4);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(3);
        when(settings.getRetryBaseDelayMs()).thenReturn(50L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(1);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(20L);

        when(positionReader.readEventLogPositionAsync())
                .thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
    }

    @Test
    @Timeout(20)
    @DisplayName("прерывание до первой попытки (без спилла) бросает батч и не продвигает курсор")
    void interruptBeforeFirstAttemptAbandonsBatchAndHoldsCursor() throws Exception {
        int batchSize = 5;
        List<EventLogPosition> savedPositions = new CopyOnWriteArrayList<>();
        AtomicInteger writeCalls = new AtomicInteger();
        EventLogWriter writer = mock(EventLogWriter.class, withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            writeCalls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        when(((EventLogPositionWriter) writer).saveEventLogPositionAsync(any())).thenAnswer(inv -> {
            savedPositions.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(null);
        });

        AtomicInteger readByExporter = setupReader(batchSize);
        var exporter = new EventLogExporter(settings, writer, positionReader, readerFactory,
                logger, metrics, context());
        exporter.setObservationRegistry(interruptingOnFirstWrite());

        assertThrows(EventLogExporterException.class, () -> exporter.start(new AtomicBoolean(false)));
        exporter.close();

        assertEquals(0, writeCalls.get(), "запись не должна вызываться на уже прерванном потоке");
        assertTrue(savedPositions.isEmpty(), "курсор не должен уйти за недоставленный батч: " + savedPositions);
        assertEquals(0L, counter("onec.log.events.lost"), "события перечитает следующая сессия, потерь быть не должно");
        assertTrue(discarded("in_flight") > 0, "взятый батч учитывается как брошенный in_flight");
        assertEquals(readByExporter.get(), discarded("in_flight") + discarded("shutdown"),
                "все прочитанные события учтены как discarded без потерь");
    }

    @Test
    @Timeout(20)
    @DisplayName("прерывание до первой попытки со спиллом не подтверждает курсор молча")
    void interruptBeforeFirstAttemptWithSpillDoesNotAdvanceCursor() throws Exception {
        int batchSize = 5;
        List<EventLogPosition> savedPositions = new CopyOnWriteArrayList<>();
        AtomicInteger writeCalls = new AtomicInteger();
        EventLogWriter primary = mock(EventLogWriter.class, withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(primary.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            writeCalls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        when(((EventLogPositionWriter) primary).saveEventLogPositionAsync(any())).thenAnswer(inv -> {
            savedPositions.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(null);
        });

        Path spillDir = tempDir.resolve("spill-interrupt");
        AtomicInteger readByExporter;
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, primary,
                     () -> CircuitBreaker.State.OPEN, 3600, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(primary, spillWriter, replayService, metrics, DESTINATION)) {
            readByExporter = setupReader(batchSize);
            var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                    logger, metrics, context());
            exporter.setObservationRegistry(interruptingOnFirstWrite());

            assertThrows(EventLogExporterException.class, () -> exporter.start(new AtomicBoolean(false)));
            exporter.close();
        }

        assertEquals(0, writeCalls.get(), "запись не должна вызываться на уже прерванном потоке");
        assertTrue(savedPositions.isEmpty(), "курсор не должен уйти за недоставленный батч: " + savedPositions);
        assertEquals(0L, counter("onec.log.events.lost"), "со спиллом при прерывании до попытки потерь быть не должно");
        assertTrue(discarded("in_flight") > 0, "взятый батч учитывается как брошенный in_flight");
        assertEquals(readByExporter.get(), discarded("in_flight") + discarded("shutdown"),
                "все прочитанные события учтены как discarded без потерь");
    }

    @Test
    @Timeout(20)
    @DisplayName("прерывание между попытками повтора бросает батч и не сдвигает курсор")
    void interruptBetweenRetryAttemptsAbandonsBatchAndHoldsCursor() throws Exception {
        int batchSize = 5;
        List<EventLogPosition> savedPositions = new CopyOnWriteArrayList<>();
        AtomicInteger writeCalls = new AtomicInteger();
        CountDownLatch firstAttempt = new CountDownLatch(1);
        EventLogWriter writer = mock(EventLogWriter.class, withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            int call = writeCalls.incrementAndGet();
            firstAttempt.countDown();
            if (call == 1) {
                Thread.currentThread().interrupt();
            }
            return CompletableFuture.failedFuture(new StorageException("transient failure"));
        });
        when(((EventLogPositionWriter) writer).saveEventLogPositionAsync(any())).thenAnswer(inv -> {
            savedPositions.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(null);
        });

        AtomicInteger readByExporter = setupReader(batchSize);
        var exporter = new EventLogExporter(settings, writer, positionReader, readerFactory,
                logger, metrics, context());

        assertThrows(EventLogExporterException.class, () -> exporter.start(new AtomicBoolean(false)));
        exporter.close();

        assertTrue(firstAttempt.await(5, SECONDS));
        assertEquals(1, writeCalls.get(), "после прерывания между попытками новых попыток быть не должно");
        assertTrue(savedPositions.isEmpty(), "курсор не должен уйти за батч с оборванными повторами: " + savedPositions);
        assertEquals(0L, counter("onec.log.events.lost"), "прерванные повторы — не LOST");
        assertTrue(discarded("in_flight") > 0, "батч с оборванными повторами учитывается как брошенный in_flight");
        assertEquals(readByExporter.get(), discarded("in_flight") + discarded("shutdown"),
                "все прочитанные события учтены как discarded без потерь");
    }

    private static ObservationRegistry interruptingOnFirstWrite() {
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        AtomicBoolean interrupted = new AtomicBoolean(false);
        observationRegistry.observationConfig().observationHandler(new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }

            @Override
            public void onStart(Observation.Context context) {
                if (WRITE_OBSERVATION.equals(context.getName()) && interrupted.compareAndSet(false, true)) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        return observationRegistry;
    }

    private AtomicInteger setupReader(int totalItems) {
        AtomicInteger emitted = new AtomicInteger(0);
        AtomicInteger returned = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int idx = emitted.incrementAndGet();
            if (idx > totalItems) {
                return null;
            }
            returned.incrementAndGet();
            return TestDataGenerator.builder()
                    .id(idx)
                    .fileName("20261006000000.lgp")
                    .endPosition(idx * 100L)
                    .lgfEndPosition(idx)
                    .build();
        });
        return returned;
    }

    private static ExportContext context() {
        return new ExportContext("test-exporter", "TestDB", "clickhouse", StorageType.CLICKHOUSE);
    }

    private long counter(String name) {
        return Math.round(registry.find(name).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum());
    }

    private long discarded(String reason) {
        return Math.round(registry.find("onec.log.events.discarded").tag("reason", reason).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum());
    }
}
