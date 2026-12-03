package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class SpillReplayServiceTest {

    @TempDir
    Path tempDir;

    private DiskSpillWriter spillWriter;
    private EventLogWriter primaryWriter;
    private AtomicReference<CircuitBreaker.State> storageState;
    private Supplier<CircuitBreaker.State> storageStateSupplier;
    private ExportMetrics metrics;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        Path spillDir = tempDir.resolve("spill");
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
        spillWriter = new DiskSpillWriter(spillDir, 100, "test", metrics);
        primaryWriter = mock(EventLogWriter.class);
        storageState = new AtomicReference<>(CircuitBreaker.State.CLOSED);
        storageStateSupplier = storageState::get;
    }

    @AfterEach
    void tearDown() {
        spillWriter.close();
    }

    /**
     * Red when the TTL purge sits inside the {@code try} that wraps {@code listSpillFiles()}: a
     * persistently failing listing (directory removed, permissions) sends control straight to the
     * catch, so unbound entries are never dropped — precisely the situation in which they pile up.
     *
     * <p>Deleting the spill directory would not reproduce it: {@code listSpillFiles} returns an empty
     * list for a missing directory rather than throwing, and an empty alive-set would drive the
     * opposite branch. The listing has to actually fail, hence the mock.
     */
    @Test
    void purgeRunsEvenWhenListingFails() throws IOException {
        DiskSpillWriter failingWriter = mock(DiskSpillWriter.class);
        when(failingWriter.listSpillFiles()).thenThrow(new IOException("listing is broken"));
        when(failingWriter.cleanup(anyLong(), anyBoolean(), anyBoolean()))
                .thenReturn(DiskSpillWriter.CleanupResult.NONE);

        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
        SpillWatermarkCoordinator coordinator = new SpillWatermarkCoordinator(
                (seq, position, lostEvents) -> fail("нечего подтверждать: последовательность не привязана"),
                items -> fail("несвязанная запись не является потерей"),
                clock::get);
        coordinator.commitListener().onSpillCommitting(tempDir.resolve("spill/orphan.jsonl"));
        assertEquals(1, coordinator.unboundCount());

        try (var service = new SpillReplayService(
                failingWriter, primaryWriter, storageStateSupplier, 60, "test", metrics)) {
            service.setSpillWatermarkCoordinator(coordinator);

            clock.addAndGet(SpillWatermarkCoordinator.UNBOUND_TTL_NANOS + 1);
            service.replayPending();
        }

        assertEquals(0, coordinator.unboundCount(), "просроченная несвязанная запись должна быть вычищена");
    }

    @Test
    void shouldReplaySpilledFiles() throws IOException {
        when(primaryWriter.writeEventLogDataAsync(anyList()))
                .thenReturn(CompletableFuture.completedFuture(null));

        spillWriter.write(TestDataGenerator.generateBatch(5));
        spillWriter.write(TestDataGenerator.generateBatch(3));
        assertEquals(2, spillWriter.getPendingFileCount());

        try (var replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, 60, "test", metrics)) {
            replayService.replayPending();

            verify(primaryWriter, times(2)).writeEventLogDataAsync(anyList());
            assertEquals(0, spillWriter.getPendingFileCount());
        }
    }

    @Test
    void shouldSkipReplayWhenStorageCircuitBreakerIsOpen() throws IOException {
        storageState.set(CircuitBreaker.State.OPEN);

        spillWriter.write(TestDataGenerator.generateBatch(5));
        assertEquals(1, spillWriter.getPendingFileCount());

        try (var replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, 60, "test", metrics)) {
            replayService.replayPending();

            verify(primaryWriter, never()).writeEventLogDataAsync(anyList());
            assertEquals(1, spillWriter.getPendingFileCount());
        }
    }

    @Test
    void shouldKeepFileOnReplayFailure() throws IOException {
        when(primaryWriter.writeEventLogDataAsync(anyList()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Storage unavailable")));

        spillWriter.write(TestDataGenerator.generateBatch(5));
        assertEquals(1, spillWriter.getPendingFileCount());

        try (var replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, 60, "test", metrics)) {
            replayService.replayPending();

            verify(primaryWriter, times(1)).writeEventLogDataAsync(anyList());
            assertEquals(1, spillWriter.getPendingFileCount());
        }
    }

    @Test
    void shouldDeleteEmptySpillFiles() throws IOException {
        spillWriter.write(List.of(TestDataGenerator.createMinimal()));
        List<Path> files = spillWriter.listSpillFiles();
        java.nio.file.Files.writeString(files.getFirst(), "");

        try (var replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, 60, "test", metrics)) {
            replayService.replayPending();

            verify(primaryWriter, never()).writeEventLogDataAsync(anyList());
            assertEquals(0, spillWriter.getPendingFileCount());
        }
    }

    @Test
    void shouldRecordReplayedMetric() throws IOException {
        when(primaryWriter.writeEventLogDataAsync(anyList()))
                .thenReturn(CompletableFuture.completedFuture(null));

        spillWriter.write(TestDataGenerator.generateBatch(7));

        try (var replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, 60, "test", metrics)) {
            replayService.replayPending();

            var counter = registry.find("onec.log.events.spill.replayed")
                    .tag("destination", "test").counter();
            assertNotNull(counter);
            assertEquals(7.0, counter.count());
        }
    }

    @Test
    void shouldDoNothingWhenNoSpillFiles() {
        try (var replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, 60, "test", metrics)) {
            replayService.replayPending();
            verify(primaryWriter, never()).writeEventLogDataAsync(anyList());
        }
    }

    @Test
    void shouldThrowOnInvalidReplayInterval() {
        assertThrows(IllegalArgumentException.class, () ->
                new SpillReplayService(spillWriter, primaryWriter, storageStateSupplier, 0, "test", metrics));
        assertThrows(IllegalArgumentException.class, () ->
                new SpillReplayService(spillWriter, primaryWriter, storageStateSupplier, -1, "test", metrics));
    }

    @Test
    void shouldThrowOnNullArguments() {
        assertThrows(NullPointerException.class, () ->
                new SpillReplayService(null, primaryWriter, storageStateSupplier, 30, "test", metrics));
        assertThrows(NullPointerException.class, () ->
                new SpillReplayService(spillWriter, null, storageStateSupplier, 30, "test", metrics));
        assertThrows(NullPointerException.class, () ->
                new SpillReplayService(spillWriter, primaryWriter, null, 30, "test", metrics));
    }

    @Test
    void shouldShutdownGracefully() {
        var replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, 60, "test", metrics);
        assertDoesNotThrow(replayService::close);
        assertDoesNotThrow(replayService::close);
    }

    @Test
    void shouldStopReplayWhenStorageBecomeUnavailable() throws IOException {
        when(primaryWriter.writeEventLogDataAsync(anyList()))
                .thenAnswer(_ -> {
                    storageState.set(CircuitBreaker.State.OPEN);
                    return CompletableFuture.completedFuture(null);
                });

        spillWriter.write(TestDataGenerator.generateBatch(3));
        spillWriter.write(TestDataGenerator.generateBatch(3));
        assertEquals(2, spillWriter.getPendingFileCount());

        try (var replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, 60, "test", metrics)) {
            replayService.replayPending();

            verify(primaryWriter, times(1)).writeEventLogDataAsync(anyList());
            assertEquals(1, spillWriter.getPendingFileCount());
        }
    }

    /**
     * Красный, если вернуть ранний выход {@code if (ttlHours <= 0 && !evictionEnabled) return;}.
     *
     * <p>Гейт расшит не ради TTL и не ради вытеснения — оба и так самоотключаются внутри
     * {@code cleanup}. Расшит он ради подметания осиротевших {@code .tmp}: те не события, и политика
     * удержания событий ими управлять не должна. Без этого теста мутация «вернуть гейт» проходит
     * молча и возвращает #56 ровно тем инсталляциям, что отключают TTL сознательно, — а
     * {@code DiskSpillWriterTest} этого не ловит, он зовёт {@code cleanup} напрямую, мимо гейта.
     */
    @Test
    void cleanupRunsWhenRetentionIsFullyDisabled() throws IOException {
        DiskSpillWriter writer = mock(DiskSpillWriter.class);
        when(writer.listSpillFiles()).thenReturn(List.of());
        when(writer.cleanup(anyLong(), anyBoolean(), anyBoolean())).thenReturn(DiskSpillWriter.CleanupResult.NONE);

        try (var service = new SpillReplayService(
                writer, primaryWriter, storageStateSupplier, 60, "test", metrics,
                0, false, null)) {
            service.replayPending();
        }

        verify(writer).cleanup(eq(0L), eq(false), anyBoolean());
    }
}
