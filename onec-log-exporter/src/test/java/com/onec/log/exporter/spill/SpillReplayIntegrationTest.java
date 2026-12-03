package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.helpers.NOPLogger;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class SpillReplayIntegrationTest {

    private static final String DESTINATION = "test-storage";

    @TempDir
    Path tempDir;

    private DiskSpillWriter diskSpillWriter;
    private EventLogWriter primaryWriter;
    private ExportMetrics metrics;
    private Supplier<CircuitBreaker.State> storageStateSupplier;

    @BeforeEach
    void setUp() {
        Path spillDir = tempDir.resolve("spill");
        metrics = mock(ExportMetrics.class);
        diskSpillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics, NOPLogger.NOP_LOGGER);
        primaryWriter = mock(EventLogWriter.class);
        storageStateSupplier = () -> CircuitBreaker.State.CLOSED;
    }

    @AfterEach
    void tearDown() {
        diskSpillWriter.close();
    }

    /**
     * The W-3a interleaving through the real stack: the file is committed, replay delivers and deletes
     * it, and only then does the exporter bind the dispatch sequence.
     *
     * <p>Red without the two-phase protocol: the late {@code register} stored a stale entry, and the
     * next reconcile — seeing the file gone — charged the batch as a loss even though replay had
     * delivered it, while the watermark stalled for up to one replay interval.
     *
     * <p>Fully deterministic: {@code replayPending()} is package-private and driven synchronously, so
     * the test itself dictates the order. No sleeps, no threads.
     */
    @Test
    void replayBeforeRegister_doesNotInflateLostMetric() throws Exception {
        List<long[]> confirmed = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger lost = new java.util.concurrent.atomic.AtomicInteger();
        SpillWatermarkCoordinator coordinator = new SpillWatermarkCoordinator(
                (seq, position, lostEvents) -> {
                    confirmed.add(new long[]{seq, position.getEndPosition()});
                    lost.addAndGet(lostEvents);
                },
                lost::addAndGet);

        try (var replayService = new SpillReplayService(
                diskSpillWriter, primaryWriter, storageStateSupplier,
                60, DESTINATION, metrics, NOPLogger.NOP_LOGGER);
             var fallbackWriter = new FallbackEventLogWriter(
                     primaryWriter, diskSpillWriter, replayService,
                     null, null, NOPLogger.NOP_LOGGER)) {

            fallbackWriter.attachSpillCoordinator(coordinator);
            when(primaryWriter.writeEventLogDataAsync(anyList()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            List<EventLogItem> batch = TestDataGenerator.generateBatch(3);
            Path spillFile = diskSpillWriter.write(batch);
            assertNotNull(spillFile);

            // Replay wins the race: the file is delivered and deleted before the bind arrives.
            replayService.replayPending();

            coordinator.register(spillFile, 42L,
                    new com.onec.log.model.EventLogPosition("20250101000000.lgp", 500L, 0L, 500L), batch.size());

            // A later cycle reconciles against a directory that no longer holds the file.
            replayService.replayPending();

            assertEquals(0, lost.get(), "доставленный replay'ем батч не должен считаться потерей");
            assertEquals(1, confirmed.size(), "seq должен быть подтверждён ровно один раз");
            assertEquals(42L, confirmed.getFirst()[0]);
            assertTrue(coordinator.isEmpty(), "координатор не должен удерживать записей");
        }
    }

    @Test
    void shouldSpillOnFailureThenReplayOnRecovery() throws Exception {
        List<EventLogItem> batch = TestDataGenerator.generateBatch(10);
        AtomicBoolean shouldFail = new AtomicBoolean(true);

        when(primaryWriter.writeEventLogDataAsync(anyList())).thenAnswer(_ -> {
            if (shouldFail.get()) {
                throw new RetryExhaustedException("Storage unavailable");
            }
            return CompletableFuture.completedFuture(null);
        });

        try (var replayService = new SpillReplayService(
                diskSpillWriter, primaryWriter, storageStateSupplier,
                60, DESTINATION, metrics, NOPLogger.NOP_LOGGER);
             var fallbackWriter = new FallbackEventLogWriter(
                     primaryWriter, diskSpillWriter, replayService,
                     null, null, NOPLogger.NOP_LOGGER)) {

            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(batch));

            assertEquals(1, diskSpillWriter.getPendingFileCount());
            verify(metrics).recordSpilled(DESTINATION, 10);

            shouldFail.set(false);

            replayService.replayPending();

            assertEquals(0, diskSpillWriter.getPendingFileCount());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<EventLogItem>> captor = ArgumentCaptor.forClass(List.class);
            verify(primaryWriter, times(2)).writeEventLogDataAsync(captor.capture());

            List<EventLogItem> replayedItems = captor.getAllValues().get(1);
            assertEquals(10, replayedItems.size());
            assertEquals(batch.getFirst().getEvent(), replayedItems.getFirst().getEvent());

            verify(metrics).recordSpillReplayed(DESTINATION, 10);
            verify(metrics, never()).recordLostItems(anyString(), anyInt());
        }
    }

    @Test
    void shouldSpillMultipleBatchesThenReplayAll() throws Exception {
        List<EventLogItem> batch1 = TestDataGenerator.generateBatch(5);
        List<EventLogItem> batch2 = TestDataGenerator.generateBatch(3);
        AtomicBoolean shouldFail = new AtomicBoolean(true);

        when(primaryWriter.writeEventLogDataAsync(anyList())).thenAnswer(_ -> {
            if (shouldFail.get()) {
                throw new RetryExhaustedException("Storage unavailable");
            }
            return CompletableFuture.completedFuture(null);
        });

        try (var replayService = new SpillReplayService(
                diskSpillWriter, primaryWriter, storageStateSupplier,
                60, DESTINATION, metrics, NOPLogger.NOP_LOGGER);
             var fallbackWriter = new FallbackEventLogWriter(
                     primaryWriter, diskSpillWriter, replayService,
                     null, null, NOPLogger.NOP_LOGGER)) {

            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(batch1));
            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(batch2));

            assertEquals(2, diskSpillWriter.getPendingFileCount());

            shouldFail.set(false);

            replayService.replayPending();

            assertEquals(0, diskSpillWriter.getPendingFileCount());
            verify(metrics).recordSpillReplayed(DESTINATION, 5);
            verify(metrics).recordSpillReplayed(DESTINATION, 3);
            verify(metrics, never()).recordLostItems(anyString(), anyInt());
        }
    }

    @Test
    void shouldPreserveEventDataThroughSpillAndReplay() throws Exception {
        EventLogItem original = TestDataGenerator.builder()
                .id(42L)
                .event("ImportantEvent")
                .user("Admin")
                .computer("SERVER-01")
                .comment("Test comment with unicode: привет")
                .session(12345L)
                .build();

        when(primaryWriter.writeEventLogDataAsync(anyList()))
                .thenThrow(new RetryExhaustedException("Storage down"))
                .thenReturn(CompletableFuture.completedFuture(null));

        try (var replayService = new SpillReplayService(
                diskSpillWriter, primaryWriter, storageStateSupplier,
                60, DESTINATION, metrics, NOPLogger.NOP_LOGGER);
             var fallbackWriter = new FallbackEventLogWriter(
                     primaryWriter, diskSpillWriter, replayService,
                     null, null, NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> singleItemBatch = List.of(original);
            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(singleItemBatch));

            assertEquals(1, diskSpillWriter.getPendingFileCount());

            replayService.replayPending();

            assertEquals(0, diskSpillWriter.getPendingFileCount());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<EventLogItem>> captor = ArgumentCaptor.forClass(List.class);
            verify(primaryWriter, times(2)).writeEventLogDataAsync(captor.capture());

            EventLogItem replayed = captor.getAllValues().get(1).getFirst();
            assertEquals(original.getId(), replayed.getId());
            assertEquals(original.getEvent(), replayed.getEvent());
            assertEquals(original.getUser(), replayed.getUser());
            assertEquals(original.getComputer(), replayed.getComputer());
            assertEquals(original.getComment(), replayed.getComment());
            assertEquals(original.getSession(), replayed.getSession());
            assertEquals(original.getDateTime(), replayed.getDateTime());
            assertEquals(original.getSeverity(), replayed.getSeverity());
        }
    }

    @Test
    void shouldNotReplayWhenStorageStillFailing() throws Exception {
        List<EventLogItem> batch = TestDataGenerator.generateBatch(5);

        when(primaryWriter.writeEventLogDataAsync(anyList()))
                .thenThrow(new RetryExhaustedException("Storage unavailable"))
                .thenReturn(CompletableFuture.failedFuture(
                        new RuntimeException("Still failing")));

        try (var replayService = new SpillReplayService(
                diskSpillWriter, primaryWriter, storageStateSupplier,
                60, DESTINATION, metrics, NOPLogger.NOP_LOGGER);
             var fallbackWriter = new FallbackEventLogWriter(
                     primaryWriter, diskSpillWriter, replayService,
                     null, null, NOPLogger.NOP_LOGGER)) {

            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(batch));
            assertEquals(1, diskSpillWriter.getPendingFileCount());

            replayService.replayPending();

            assertEquals(1, diskSpillWriter.getPendingFileCount());
            verify(metrics, never()).recordSpillReplayed(anyString(), anyInt());
        }
    }

    @Test
    void shouldHandlePartialReplayFailure() throws Exception {
        List<EventLogItem> batch1 = TestDataGenerator.generateBatch(5);
        List<EventLogItem> batch2 = TestDataGenerator.generateBatch(3);
        AtomicBoolean shouldFail = new AtomicBoolean(true);

        when(primaryWriter.writeEventLogDataAsync(anyList())).thenAnswer(_ -> {
            if (shouldFail.get()) {
                throw new RetryExhaustedException("Storage unavailable");
            }
            return CompletableFuture.completedFuture(null);
        });

        try (var replayService = new SpillReplayService(
                diskSpillWriter, primaryWriter, storageStateSupplier,
                60, DESTINATION, metrics, NOPLogger.NOP_LOGGER);
             var fallbackWriter = new FallbackEventLogWriter(
                     primaryWriter, diskSpillWriter, replayService,
                     null, null, NOPLogger.NOP_LOGGER)) {

            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(batch1));
            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(batch2));
            assertEquals(2, diskSpillWriter.getPendingFileCount());

            shouldFail.set(false);
            when(primaryWriter.writeEventLogDataAsync(anyList()))
                    .thenReturn(CompletableFuture.completedFuture(null))
                    .thenReturn(CompletableFuture.failedFuture(
                            new RuntimeException("Intermittent failure")));

            replayService.replayPending();

            assertEquals(1, diskSpillWriter.getPendingFileCount());
            verify(metrics).recordSpillReplayed(DESTINATION, 5);
        }
    }

    @Test
    void shouldReplayRemainingAfterPartialFailureOnSecondAttempt() throws Exception {
        List<EventLogItem> batch1 = TestDataGenerator.generateBatch(5);
        List<EventLogItem> batch2 = TestDataGenerator.generateBatch(3);
        AtomicBoolean shouldFail = new AtomicBoolean(true);

        when(primaryWriter.writeEventLogDataAsync(anyList())).thenAnswer(_ -> {
            if (shouldFail.get()) {
                throw new RetryExhaustedException("Storage unavailable");
            }
            return CompletableFuture.completedFuture(null);
        });

        try (var replayService = new SpillReplayService(
                diskSpillWriter, primaryWriter, storageStateSupplier,
                60, DESTINATION, metrics, NOPLogger.NOP_LOGGER);
             var fallbackWriter = new FallbackEventLogWriter(
                     primaryWriter, diskSpillWriter, replayService,
                     null, null, NOPLogger.NOP_LOGGER)) {

            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(batch1));
            assertThrows(SpilledToBufferException.class,
                    () -> fallbackWriter.writeEventLogDataAsync(batch2));

            shouldFail.set(false);
            when(primaryWriter.writeEventLogDataAsync(anyList()))
                    .thenReturn(CompletableFuture.completedFuture(null))
                    .thenReturn(CompletableFuture.failedFuture(
                            new RuntimeException("Intermittent")))
                    .thenReturn(CompletableFuture.completedFuture(null));

            replayService.replayPending();
            assertEquals(1, diskSpillWriter.getPendingFileCount());

            replayService.replayPending();
            assertEquals(0, diskSpillWriter.getPendingFileCount());

            verify(metrics).recordSpillReplayed(DESTINATION, 5);
            verify(metrics).recordSpillReplayed(DESTINATION, 3);
        }
    }
}
