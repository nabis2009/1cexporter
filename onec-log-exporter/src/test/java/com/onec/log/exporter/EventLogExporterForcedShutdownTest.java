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
import com.onec.log.exporter.spill.CloseBudget;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Forced-shutdown behaviour: the drain must fit inside {@code shutdownForceTimeoutSec}, must not run
 * the retry schedule after {@code shutdownNow()}, and must account every event exactly once.
 *
 * <p>The trickiest case here is a write that settles <em>after</em> the deadline. The exporter has
 * already walked away, but {@code FallbackEventLogWriter.writeEventLogDataAsync} registered an
 * {@code exceptionally} stage that still runs. The exporter accounts the abandoned batch once, when
 * it lets go of it, and the decorator counts nothing (ADR-0012) — counting at both ends would rebuild,
 * one layer up, the double-accounting removed from the storages. A test with a never-completing
 * future cannot see this: the second increment only exists once the future settles.
 *
 * @see EventLogExporterShutdownSpillTest the graceful-phase guard, which must stay green
 */
class EventLogExporterForcedShutdownTest {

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
        when(settings.getCollectedFactor()).thenReturn(4);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(1);
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(1);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(50L);

        when(positionReader.readEventLogPositionAsync())
                .thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
    }

    /**
     * AC: forced shutdown fits the configured budget even when the backend never answers. Before the
     * fix the drain reset its own interrupt flag, so the retry layer saw no cancellation and worked
     * through the full backoff schedule — {@code shutdownForceTimeoutSec} bounded nothing.
     */
    @Test
    @Timeout(30)
    @DisplayName("Forced shutdown completes within the configured budget on a hung backend")
    void forcedShutdownCompletesWithinForceTimeout() throws Exception {
        int totalItems = 20;
        EventLogWriter hungWriter = mock(EventLogWriter.class);
        when(hungWriter.writeEventLogDataAsync(any())).thenAnswer(_ -> new CompletableFuture<Void>());

        setupReaderWithIncreasingIds(totalItems);
        var exporter = new EventLogExporter(settings, hungWriter, positionReader, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);

        await().atMost(15, SECONDS).until(() -> readItemCount() >= totalItems);

        long startNanos = System.nanoTime();
        token.set(true);
        thread.join(20_000);
        exporter.close();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        long budgetMs = TimeUnit.SECONDS.toMillis(
                settings.getShutdownGracefulTimeoutSec() + settings.getShutdownForceTimeoutSec());
        assertTrue(elapsedMs < budgetMs + 5_000,
                "forced shutdown took " + elapsedMs + "ms, budget is " + budgetMs + "ms + margin");
    }

    /**
     * AC: no retries after {@code shutdownNow()}. With five attempts and a one-second base delay a
     * single retried batch would spend ~15s in backoff alone — many times the 2s forced budget — so
     * finishing inside the budget is proof the schedule did not run.
     */
    @Test
    @Timeout(40)
    @DisplayName("The forced drain does not run the retry schedule")
    void forcedDrainDoesNotRunRetrySchedule() throws Exception {
        when(settings.getRetryAttempts()).thenReturn(5);
        when(settings.getRetryBaseDelayMs()).thenReturn(1000L);

        int totalItems = 20;
        var writeCalls = new AtomicInteger();
        EventLogWriter failingWriter = mock(EventLogWriter.class);
        when(failingWriter.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            writeCalls.incrementAndGet();
            return CompletableFuture.failedFuture(new StorageException("backend down"));
        });

        setupReaderWithIncreasingIds(totalItems);
        var exporter = new EventLogExporter(settings, failingWriter, positionReader, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);

        await().atMost(20, SECONDS).until(() -> writeCalls.get() > 0);

        long startNanos = System.nanoTime();
        token.set(true);
        thread.join(30_000);
        exporter.close();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertTrue(elapsedMs < 8_000,
                "shutdown took " + elapsedMs + "ms — the retry backoff schedule must not run "
                        + "during the forced drain");
    }

    /**
     * AC: {@code events.lost} is counted exactly once under forced shutdown, with no race between the
     * shutdown accounting and the drain threads. Repeated because the defect it guards was a race:
     * the old code read {@code queue.size()} while drain threads were still pulling from that queue.
     */
    @RepeatedTest(3)
    @Timeout(30)
    @DisplayName("Shutdown loss is counted exactly once, with concurrent drain threads")
    void shutdownLostCountedExactlyOnce() throws Exception {
        when(settings.getWritingMaxDop()).thenReturn(3);
        // Queue capacity above the item count, so the hung writers cannot stall the reader and the
        // assertion below can pin an exact number instead of "whatever got read".
        when(settings.getCollectedFactor()).thenReturn(10);

        int totalItems = 20;
        EventLogWriter hungWriter = mock(EventLogWriter.class);
        when(hungWriter.writeEventLogDataAsync(any())).thenAnswer(_ -> new CompletableFuture<Void>());

        setupReaderWithIncreasingIds(totalItems);
        var exporter = new EventLogExporter(settings, hungWriter, positionReader, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);

        await().atMost(15, SECONDS).until(() -> readItemCount() >= totalItems);
        token.set(true);
        thread.join(20_000);
        exporter.close();

        // No position writer at all, so nothing survives a restart: every event is a real loss,
        // counted once — not once per drain thread and once more by the shutdown sweep.
        assertEquals((long) totalItems, counterTotal("onec.log.events.lost"),
                "every read event must be counted lost exactly once");
        assertEquals(0L, counterTotal("onec.log.events.discarded"),
                "without a persisted cursor nothing is merely discarded");
    }

    /**
     * The blocker case: the write settles <em>after</em> the deadline. The exporter accounts the
     * abandoned batch when it lets go of it — as lost here, because the writer persists no cursor and
     * nothing will re-read it — and the late failure in the decorator must not count it again.
     *
     * <p>The late failure is an {@link Error}, the one failure the decorator does not spill, so it takes
     * its terminal branch without touching the spill disk — which keeps the assertion about ownership,
     * not about spill mechanics. By then the exporter no longer waits for the write, so the Error does
     * not fail the session (ADR-0013): it only settles a batch already abandoned.
     */
    @Test
    @Timeout(60)
    @DisplayName("A write failing after the deadline is counted once, when the exporter abandons it")
    void lateFailureAfterDeadlineCountedOnce() throws Exception {
        int totalItems = 5;
        when(settings.getPortion()).thenReturn(totalItems * 2);

        AtomicInteger settled = new AtomicInteger();
        EventLogWriter latePrimary = mock(EventLogWriter.class);
        when(latePrimary.writeEventLogDataAsync(any())).thenAnswer(_ ->
                CompletableFuture.supplyAsync(
                        () -> {
                            settled.incrementAndGet();
                            throw new Error("unspillable, settled late");
                        },
                        CompletableFuture.delayedExecutor(2, SECONDS)));

        Path spillDir = tempDir.resolve("spill-late-failure");
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, latePrimary,
                     () -> CircuitBreaker.State.OPEN, 1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(latePrimary, spillWriter, replayService,
                     metrics, DESTINATION)) {

            setupReaderWithIncreasingIds(totalItems);
            var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);

            await().atMost(15, SECONDS).until(() -> readItemCount() >= totalItems);
            token.set(true);
            thread.join(20_000);

            // The abandoned batches and the queue remainder are accounted by the time the exporter stops.
            assertEquals((long) totalItems, counterTotal("onec.log.events.lost"),
                    "the exporter accounts what it lets go of, when it lets go of it");

            // Once the write settles, the decorator counts nothing on top.
            await().atMost(30, SECONDS).until(() -> settled.get() > 0);
            Thread.sleep(1000); // let a second increment land, so the assertion below can catch it
            assertEquals((long) totalItems, counterTotal("onec.log.events.lost"),
                    "each event must be counted exactly once");
        }
    }

    /**
     * The same handover, but the late failure is an exception: the decorator spills the batch, so nothing
     * is lost at all. The watermark must not have advanced past the abandoned batch either — its fate
     * was unknown when the exporter let go of it.
     *
     * <p>Until issue #38 this test had to leave the exporter un-closed, because {@code close()} armed
     * the spill buffer before the late write could reach it — the workaround was the defect in miniature.
     * Now {@code close()} drains first, so the decorator is closed <em>before</em> the assertions and the
     * spill still happens. It is closed directly rather than through {@code exporter.close()}: the
     * exporter budgets its writer close at {@code max(1, graceful + force)} = 2s here, the late failure
     * lands at ~2s too, and routing the drain through that would race {@code interruptStragglers}.
     */
    @Test
    @Timeout(60)
    @DisplayName("A failed write settling after the deadline is spilled, not lost")
    void lateSpillAfterDeadlineKeepsLostZero() throws Exception {
        int totalItems = 5;
        when(settings.getPortion()).thenReturn(totalItems * 2);

        var savedIds = new CopyOnWriteArrayList<Long>();
        EventLogWriter latePrimary = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(latePrimary.writeEventLogDataAsync(any())).thenAnswer(_ ->
                CompletableFuture.supplyAsync(
                        () -> { throw new StorageException("spillable, settled late"); },
                        CompletableFuture.delayedExecutor(2, SECONDS)));
        when(((EventLogPositionWriter) latePrimary).saveEventLogPositionAsync(any()))
                .thenAnswer(inv -> {
                    savedIds.add(((EventLogPosition) inv.getArgument(0)).getId());
                    return CompletableFuture.completedFuture(null);
                });

        Path spillDir = tempDir.resolve("spill-late-success");
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, latePrimary,
                     () -> CircuitBreaker.State.OPEN, 1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(latePrimary, spillWriter, replayService,
                     metrics, DESTINATION, null, new CloseBudget(10_000L, 30_000L))) {

            setupReaderWithIncreasingIds(totalItems);
            var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);

            await().atMost(15, SECONDS).until(() -> readItemCount() >= totalItems);
            token.set(true);
            thread.join(20_000);

            assertTrue(savedIds.isEmpty(),
                    "the cursor must not advance past a batch whose fate is unknown: " + savedIds);

            // No Awaitility: close() itself waits for the abandoned write, so by the time it returns
            // the batch has either reached the disk or failed for good — and counts nowhere: it was
            // accounted when abandoned.
            fallback.close();

            assertEquals(totalItems, totalSpilledItems(spillWriter),
                    "close() must hold the buffer open until the abandoned write settles");
            assertEquals(0L, counterTotal("onec.log.events.lost"),
                    "the decorator spilled every abandoned batch — nothing is lost");
            assertEquals((long) totalItems, counterTotal("onec.log.events.discarded"),
                    "the cursor stayed before every abandoned event, so all of them are re-read");
            exporter.close();
        }
    }

    /**
     * The configuration that motivated the drain's budget arithmetic: both shutdown timeouts at zero,
     * so {@code closeResourcesInParallel} floors its budget at one second — less than the drain's own
     * 2s default. A drain that took its configured time regardless would blow that budget on every
     * ordinary stop. Because the ceiling is the <em>remaining</em> budget, {@code close()} fits.
     *
     * <p>The writer is given the budget the decorator computes for 0/0, so this pins the same
     * arithmetic the starter performs.
     *
     * <p>The assertion is on the straggler interrupt, not on an exception. An over-budget drain does
     * <em>not</em> fail {@code close()}: {@code joinWithinBudget} interrupts the closer thread, the
     * drain yields to that at once and the thread exits well inside the 500ms grace, so
     * {@code stillAlive} stays false and no {@code "Resource close timed out"} is raised. What is
     * observable is the WARN and a close that had to be cut short — which is precisely what the
     * remaining-budget ceiling exists to avoid.
     */
    @Test
    @Timeout(60)
    @DisplayName("A collapsed shutdown budget still closes cleanly with spill enabled")
    void closeFitsACollapsedShutdownBudget() throws Exception {
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(0);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(0);

        int totalItems = 10;
        EventLogWriter hungWriter = mock(EventLogWriter.class);
        when(hungWriter.writeEventLogDataAsync(any())).thenAnswer(_ -> new CompletableFuture<Void>());

        Path spillDir = tempDir.resolve("spill-collapsed-budget");
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, hungWriter,
                     () -> CircuitBreaker.State.OPEN, 1, DESTINATION, metrics);
             // Exactly what SpillStorageFactoryDecorator derives from graceful=0, force=0:
             // the default 2s drain against a budget floored at max(1, 0) * 1000.
             var fallback = new FallbackEventLogWriter(hungWriter, spillWriter, replayService,
                     metrics, DESTINATION, null, new CloseBudget(2_000L, 1_000L))) {

            setupReaderWithIncreasingIds(totalItems);
            var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);

            await().atMost(15, SECONDS).until(() -> readItemCount() >= totalItems);
            token.set(true);
            thread.join(20_000);

            assertDoesNotThrow(exporter::close);
            verify(logger, never())
                    .warn(contains("Resource close did not finish"), any(Object.class));
        }
    }

    /**
     * Part C: undispatched events are a discard, not a loss, when the cursor survives a restart —
     * they never got a dispatch sequence, so the watermark never moved past them.
     */
    @Test
    @Timeout(30)
    @DisplayName("Undispatched events count as discarded when the cursor persists")
    void discardedNotCountedAsLostWhenCursorPersists() throws Exception {
        int totalItems = 20;
        EventLogWriter hungWriter = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(hungWriter.writeEventLogDataAsync(any())).thenAnswer(_ -> new CompletableFuture<Void>());
        when(((EventLogPositionWriter) hungWriter).saveEventLogPositionAsync(any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        setupReaderWithIncreasingIds(totalItems);
        var exporter = new EventLogExporter(settings, hungWriter, positionReader, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);

        await().atMost(15, SECONDS).until(() -> readItemCount() >= totalItems);
        token.set(true);
        thread.join(20_000);
        exporter.close();

        assertTrue(counterTotal("onec.log.events.discarded") > 0,
                "the queue remainder must be reported as discarded, not lost");
    }

    /**
     * The discriminator must look at what actually persists, not at the declared interface:
     * {@link FallbackEventLogWriter} implements {@code EventLogPositionWriter} unconditionally, so an
     * {@code instanceof} check would call this cursor persistent and hide a genuine loss — in the
     * RPO-safe configuration, of all places.
     */
    @Test
    @Timeout(30)
    @DisplayName("Loss stays loss when the spill decorator wraps a writer without a cursor")
    void discardedCountedAsLostWhenPrimaryHasNoPositionWriter() throws Exception {
        int totalItems = 20;
        EventLogWriter hungWriter = mock(EventLogWriter.class); // no EventLogPositionWriter
        when(hungWriter.writeEventLogDataAsync(any())).thenAnswer(_ -> new CompletableFuture<Void>());

        Path spillDir = tempDir.resolve("spill-no-cursor");
        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, hungWriter,
                     () -> CircuitBreaker.State.OPEN, 1, DESTINATION, metrics);
             // Drain disabled deliberately: hungWriter never settles, so there is nothing to wait for
             // and nothing to spill. With the default 2s the drain and this exporter's 2s closer budget
             // would expire together, and closeResourcesInParallel would sometimes add a spurious
             // "Resource close timed out" — a property of the shared budget (issue #38), not of this test.
             var fallback = new FallbackEventLogWriter(hungWriter, spillWriter, replayService,
                     metrics, DESTINATION, null, new CloseBudget(0L, 2_000L))) {

            setupReaderWithIncreasingIds(totalItems);
            var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);

            await().atMost(15, SECONDS).until(() -> readItemCount() >= totalItems);
            token.set(true);
            thread.join(20_000);

            assertEquals(0L, counterTotal("onec.log.events.discarded"),
                    "nothing is re-readable here — the decorator does not persist the cursor");
            assertTrue(counterTotal("onec.log.events.lost") > 0,
                    "the queue remainder is a genuine loss and must be counted as one");
            exporter.close();
        }
    }

    // --- helpers -----------------------------------------------------------------------------------

    private final AtomicInteger readCount = new AtomicInteger();

    private void setupReaderWithIncreasingIds(int totalItems) {
        readCount.set(0);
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
            readCount.decrementAndGet();
            return null;
        });
    }

    private int readItemCount() {
        return readCount.get();
    }

    private static ExportContext context() {
        return new ExportContext("exp-forced", "TestDB", "00000001.lgp", StorageType.CLICKHOUSE);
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

    private static int totalSpilledItems(DiskSpillWriter spillWriter) throws java.io.IOException {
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
