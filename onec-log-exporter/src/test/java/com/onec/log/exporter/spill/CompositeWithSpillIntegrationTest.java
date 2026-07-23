package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.composite.CompositeEventLogWriter;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Integration of {@link CompositeEventLogWriter} fan-out with per-child disk spill (task 8.4.2).
 *
 * <p>Each child of the composite is an independent {@link FallbackEventLogWriter}. When one backend is down
 * its child spills the batch to its own disk buffer while the healthy child writes immediately; the composite
 * future completes exceptionally (SpilledToBufferException), so the exporter holds the cursor. When the failed
 * backend recovers, its spill replays — at-least-once per child (the healthy child already has the batch).
 */
@SuppressWarnings("removal") // integrates the deprecated-for-removal CompositeEventLogWriter with per-child spill (removed in the 3.0 sweep)
class CompositeWithSpillIntegrationTest {

    @TempDir
    Path tempDir;

    private ExportMetrics metrics;

    @BeforeEach
    void setUp() {
        metrics = new ExportMetrics(new SimpleMeterRegistry());
    }

    @Test
    @SuppressWarnings("resource") // composite is a thin fan-out; its children own/close the real resources
    void oneBackendDownSpillsWhileHealthyChildWritesThenReplayDrains() throws Exception {
        var healthyWritten = new ConcurrentLinkedQueue<Long>();
        var failedWritten = new ConcurrentLinkedQueue<Long>();
        AtomicBoolean failedDown = new AtomicBoolean(true);

        EventLogWriter healthyPrimary = recordingPrimary(new AtomicBoolean(false), healthyWritten);
        EventLogWriter failingPrimary = recordingPrimary(failedDown, failedWritten);

        Path healthySpill = tempDir.resolve("spill-healthy");
        Path failedSpill = tempDir.resolve("spill-failed");

        try (var healthySpillWriter = new DiskSpillWriter(healthySpill, 100, "healthy", metrics);
             var healthyReplay = new SpillReplayService(healthySpillWriter, healthyPrimary,
                     () -> CircuitBreaker.State.CLOSED, 60, "healthy", metrics);
             var healthyFallback = new FallbackEventLogWriter(healthyPrimary, healthySpillWriter, healthyReplay, metrics, "healthy");
             var failedSpillWriter = new DiskSpillWriter(failedSpill, 100, "failed", metrics);
             var failedReplay = new SpillReplayService(failedSpillWriter, failingPrimary,
                     () -> failedDown.get() ? CircuitBreaker.State.OPEN : CircuitBreaker.State.CLOSED,
                     60, "failed", metrics);
             var failedFallback = new FallbackEventLogWriter(failingPrimary, failedSpillWriter, failedReplay, metrics, "failed")) {

            var composite = new CompositeEventLogWriter(List.of(healthyFallback, failedFallback));
            List<EventLogItem> batch = TestDataGenerator.generateBatch(5);

            // Phase 1 — one backend down: healthy child writes, failed child spills; composite fails (SPILLED).
            var batchFuture = composite.writeEventLogDataAsync(batch);
            CompletionException ex = assertThrows(CompletionException.class, batchFuture::join);
            assertInstanceOf(SpilledToBufferException.class, rootSpilled(ex));

            assertEquals(5, healthyWritten.size(), "healthy child must write immediately");
            assertEquals(0, failedWritten.size(), "failed child must not write while down");
            assertEquals(1, failedSpillWriter.getPendingFileCount(), "failed child must spill the batch");
            assertEquals(0, healthySpillWriter.getPendingFileCount(), "healthy child must not spill");

            // Phase 2 — failed backend recovers: its spill replays (at-least-once for this child).
            failedDown.set(false);
            failedReplay.replayPending();
            await().atMost(10, SECONDS).pollInterval(100, MILLISECONDS)
                    .until(() -> failedSpillWriter.getPendingFileCount() == 0);

            assertEquals(5, failedWritten.size(), "recovered child must receive the spilled batch on replay");
            assertEquals(5, healthyWritten.size(), "healthy child must not be re-written by the other child's replay");
        }
    }

    // --- helpers -----------------------------------------------------------------------------------

    /** Position-aware primary: fails retryably while {@code down}, else records written item ids. */
    private static EventLogWriter recordingPrimary(AtomicBoolean down, ConcurrentLinkedQueue<Long> written) {
        EventLogWriter primary = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(primary.writeEventLogDataAsync(any())).thenAnswer(inv -> {
            if (down.get()) {
                return CompletableFuture.failedFuture(new StorageException("backend down"));
            }
            List<EventLogItem> batch = inv.getArgument(0);
            batch.forEach(it -> written.add(it.getId()));
            return CompletableFuture.completedFuture(null);
        });
        when(((EventLogPositionWriter) primary).saveEventLogPositionAsync(any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        return primary;
    }

    private static Throwable rootSpilled(Throwable t) {
        Throwable c = t;
        while (c != null) {
            if (c instanceof SpilledToBufferException) {
                return c;
            }
            c = c.getCause();
        }
        return t;
    }
}
