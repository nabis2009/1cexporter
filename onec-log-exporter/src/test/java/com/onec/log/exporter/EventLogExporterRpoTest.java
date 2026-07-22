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
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * RPO-safety of the full export pipeline (reader → exporter → {@link FallbackEventLogWriter} spill →
 * {@link SpillReplayService} → cursor watermark), exercised end-to-end in the JVM without containers.
 *
 * <p>Unlike {@code EventLogExporterTest.testWatermarkAdvancesWhenAllBatchesSpill} — which uses a plain
 * mock writer, so no {@code SpillWatermarkCoordinator} is created and the SPILLED branch falls through
 * to confirm — these tests wire a <em>real</em> {@link FallbackEventLogWriter}. That makes the exporter
 * create and attach the coordinator ({@code EventLogExporter#initializeReader}), so SPILLED genuinely
 * <em>holds</em> the cursor until replay. Covers the RPO acceptance criteria:
 * <ul>
 *   <li>R1 — the durable cursor never advances past data only on the (unreplicated) spill disk;</li>
 *   <li>R2 — terminal loss advances the watermark (no deadlock / cursor freeze);</li>
 *   <li>R3 (unit-level) — after replay, the held cursor advances to the last replayed position;</li>
 *   <li>R4 — {@code spilled}/{@code replayed}/{@code lost} metrics are correct;</li>
 *   <li>R6 — with spill disabled (plain writer), cursor behaviour is unchanged.</li>
 * </ul>
 *
 * @see com.onec.log.exporter.spill.SpillWatermarkCoordinator
 */
class EventLogExporterRpoTest {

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
    }

    /**
     * R1 + R3 + R4: while the storage is down every batch spills and the cursor is HELD (no position is
     * persisted past spilled data). Once storage recovers, the replay service drains the spill files and
     * the held cursor advances to the last position — with correct spilled/replayed metrics and no loss.
     */
    @Test
    @Timeout(30)
    void spilledBatchesHoldCursorUntilReplayThenAdvance() throws Exception {
        int totalItems = 20;
        AtomicBoolean storageDown = new AtomicBoolean(true);

        var savedIds = new CopyOnWriteArrayList<Long>();
        var replayedIds = new ConcurrentLinkedQueue<Long>();
        EventLogWriter primary = positionAwareWriter(storageDown, savedIds, replayedIds);

        Path spillDir = tempDir.resolve("spill");
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, primary,
                     () -> storageDown.get() ? CircuitBreaker.State.OPEN : CircuitBreaker.State.CLOSED,
                     1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(primary, spillWriter, replayService, metrics, DESTINATION)) {

            setupReaderWithIncreasingIds(totalItems);
            var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);

            // Phase 1 — storage down: every item spills (batch boundaries vary), and the cursor is held
            // (nothing is persisted while the data lives only on the unreplicated spill disk). The CB is
            // OPEN so no replay runs; spill files stay on disk for us to count.
            await().atMost(15, SECONDS).until(() -> totalSpilledItems(spillWriter) == totalItems);
            assertTrue(savedIds.isEmpty(),
                    "cursor must be HELD while data is only on the spill disk, but persisted: " + savedIds);

            // Phase 2 — storage recovers: the scheduled replay drains the spill and the cursor advances.
            storageDown.set(false);
            await().atMost(15, SECONDS).until(() ->
                    !savedIds.isEmpty() && savedIds.get(savedIds.size() - 1) == totalItems
                            && spillWriter.getPendingFileCount() == 0);

            token.set(true);
            thread.join(5000);
            exporter.close();
        }

        assertEquals((long) totalItems, counterTotal("onec.log.events.spilled.exported"),
                "every spilled item must be counted");
        assertEquals((long) totalItems, counterTotal("onec.log.events.spill.replayed"),
                "every replayed item must be counted");
        assertEquals(0L, counterTotal("onec.log.events.lost"), "nothing must be lost — all replayed");
    }

    /**
     * R2: terminal loss (circuit breaker OPEN, no spill decorator) must ADVANCE the watermark — the data
     * is gone and no replay will ever confirm it, so holding the cursor would freeze the pipeline forever.
     */
    @Test
    @Timeout(20)
    void terminalLossAdvancesCursorWithoutFreeze() throws Exception {
        int totalItems = 20;
        var savedIds = new CopyOnWriteArrayList<Long>();

        EventLogWriter losingWriter = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(losingWriter.writeEventLogDataAsync(any())).thenAnswer(_ ->
                CompletableFuture.failedFuture(
                        new CircuitBreakerOpenException(DESTINATION, Duration.ofSeconds(30))));
        when(((EventLogPositionWriter) losingWriter).saveEventLogPositionAsync(any()))
                .thenAnswer(inv -> {
                    savedIds.add(((EventLogPosition) inv.getArgument(0)).getId());
                    return CompletableFuture.completedFuture(null);
                });

        setupReaderWithIncreasingIds(totalItems);
        var exporter = new EventLogExporter(settings, losingWriter, positionReader, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);

        await().atMost(15, SECONDS).until(() ->
                !savedIds.isEmpty() && savedIds.get(savedIds.size() - 1) == totalItems);

        token.set(true);
        thread.join(5000);
        exporter.close();

        assertEquals((long) totalItems, savedIds.get(savedIds.size() - 1),
                "terminal loss must not freeze the cursor — watermark advances to the last item");
        assertEquals((long) totalItems, counterTotal("onec.log.events.lost"), "all lost items counted");
        assertEquals(0L, counterTotal("onec.log.events.spill.replayed"), "no replay without spill");
    }

    /**
     * R6 (§10 regression): with spill disabled (a plain position-aware writer, no decorator → no
     * coordinator), a healthy storage advances the cursor exactly as before — through to the last item.
     */
    @Test
    @Timeout(20)
    void spillDisabledLeavesCursorBehaviourUnchanged() throws Exception {
        int totalItems = 20;
        var savedIds = new CopyOnWriteArrayList<Long>();

        EventLogWriter plainWriter = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(plainWriter.writeEventLogDataAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(((EventLogPositionWriter) plainWriter).saveEventLogPositionAsync(any()))
                .thenAnswer(inv -> {
                    savedIds.add(((EventLogPosition) inv.getArgument(0)).getId());
                    return CompletableFuture.completedFuture(null);
                });

        setupReaderWithIncreasingIds(totalItems);
        var exporter = new EventLogExporter(settings, plainWriter, positionReader, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);

        await().atMost(15, SECONDS).until(() ->
                !savedIds.isEmpty() && savedIds.get(savedIds.size() - 1) == totalItems);

        token.set(true);
        thread.join(5000);
        exporter.close();

        // Persisted watermark must be strictly increasing (no rollback) and end at the last item.
        for (int i = 1; i < savedIds.size(); i++) {
            assertTrue(savedIds.get(i) > savedIds.get(i - 1),
                    "persisted watermark ids must be strictly increasing: " + savedIds);
        }
        assertEquals((long) totalItems, savedIds.get(savedIds.size() - 1));
        assertEquals(0L, counterTotal("onec.log.events.spilled.exported"), "no spill when disabled");
        assertEquals(0L, counterTotal("onec.log.events.lost"), "no loss on healthy storage");
    }

    // --- helpers -----------------------------------------------------------------------------------

    /**
     * A position-aware primary writer that fails writes (spilling them) while {@code storageDown} is set,
     * and succeeds once it clears — recording the ids it accepts (incl. via the replay path) and the
     * positions saved to it.
     */
    private static EventLogWriter positionAwareWriter(AtomicBoolean storageDown,
                                                      List<Long> savedIds,
                                                      ConcurrentLinkedQueue<Long> writtenIds) {
        EventLogWriter primary = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(primary.writeEventLogDataAsync(any())).thenAnswer(inv -> {
            if (storageDown.get()) {
                return CompletableFuture.failedFuture(new StorageException("storage unavailable"));
            }
            List<EventLogItem> batch = inv.getArgument(0);
            batch.forEach(it -> writtenIds.add(it.getId()));
            return CompletableFuture.completedFuture(null);
        });
        when(((EventLogPositionWriter) primary).saveEventLogPositionAsync(any()))
                .thenAnswer(inv -> {
                    savedIds.add(((EventLogPosition) inv.getArgument(0)).getId());
                    return CompletableFuture.completedFuture(null);
                });
        return primary;
    }

    private void setupReaderWithIncreasingIds(int totalItems) {
        var readCount = new java.util.concurrent.atomic.AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int count = readCount.incrementAndGet();
            if (count <= totalItems) {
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
        return new ExportContext("exp-rpo", "TestDB", "00000001.lgp", StorageType.CLICKHOUSE);
    }

    /** Total number of items currently held across all spill files (files are complete once listed). */
    private static int totalSpilledItems(DiskSpillWriter spillWriter) throws IOException {
        int sum = 0;
        for (Path file : spillWriter.listSpillFiles()) {
            sum += spillWriter.read(file).size();
        }
        return sum;
    }

    private static Thread startInBackground(EventLogExporter exporter, AtomicBoolean token) {
        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected on shutdown.
            }
        });
        thread.start();
        return thread;
    }

    /** Sums all counters registered under {@code name}, regardless of tags. */
    private long counterTotal(String name) {
        return (long) registry.find(name).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum();
    }
}
