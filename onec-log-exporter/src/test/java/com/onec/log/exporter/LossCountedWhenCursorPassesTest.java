package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A batch the storage and the spill buffer both did not take is a <em>lost</em> batch only once the
 * cursor moves past it (GitLab #126, ADR-0012). Until then a stop hands its events back to the next
 * session, which re-reads them, so they are <em>discarded</em>, not lost.
 *
 * <p>Every scenario pins the batch boundaries the same way: ids 1..K reach the storage first, and the
 * batch holding id K settles only once K+1..K+M are all queued, so the next claim takes exactly
 * K+1..K+M — the batch the scenario is about. One writer thread keeps the order.
 */
class LossCountedWhenCursorPassesTest {

    private static final String DESTINATION = "clickhouse";
    private static final int K = 5;
    private static final int M = 5;

    @TempDir
    Path tempDir;

    private EventLogExporterSettings settings;
    private EventLogReader reader;
    private EventLogReaderFactory readerFactory;
    private Logger logger;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;
    private final AtomicInteger readCount = new AtomicInteger();
    /** Opened when the storage receives the batch holding id K; item K+1 is not read before that. */
    private final CountDownLatch sawK = new CountDownLatch(1);
    /**
     * When set, the events above K carry it as their data: enough to make their batch outgrow a 1 MB
     * spill buffer, which then refuses it — a batch neither the storage nor the buffer takes.
     */
    private volatile @Nullable String bulkAboveK;

    @BeforeEach
    void setUp() {
        settings = mock(EventLogExporterSettings.class);
        reader = mock(EventLogReader.class);
        readerFactory = mock(EventLogReaderFactory.class);
        logger = mock(Logger.class);
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);

        when(settings.getLogFolder()).thenReturn(tempDir.toString());
        when(settings.getPortion()).thenReturn(M);
        when(settings.getWritingMaxDop()).thenReturn(1);
        when(settings.getCollectedFactor()).thenReturn(2);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(1);
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(1);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(50L);

        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        readCount.set(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int n = readCount.incrementAndGet();
            if (n == K + 1) {
                assertTrue(sawK.await(10, SECONDS), "the batch holding id K never reached the storage");
            }
            if (n <= K + M) {
                var item = TestDataGenerator.builder().id(n).fileName("00000001.lgp")
                        .endPosition(n * 10L).lgfEndPosition(n);
                String bulk = bulkAboveK;
                if (n > K && bulk != null) {
                    item.data(bulk);
                }
                return item.build();
            }
            throw new EventLogReaderTimeoutException("caught up");
        });
    }

    /**
     * Case 1. The exporter abandons the batch at the forced-shutdown deadline and its write fails only
     * after the decorator gave up its close drain, on a closed spill buffer. The cursor never moved past
     * it, so the events are re-read: {@code in_flight}, not lost — whatever the decorator sees later.
     */
    @Test
    @Timeout(60)
    @DisplayName("An abandoned batch failing after the close drain is discarded in flight, not lost")
    void abandonedBatchWithDecoratorIsDiscardedInFlight() throws Exception {
        var storage = new ScriptedStorage(batch -> containsAbove(batch, K)
                ? storageHangs() : null);
        Logger decoratorLogger = mock(Logger.class);

        try (var spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> CircuitBreaker.State.OPEN, 60, DESTINATION, metrics);
             // drain 300ms inside the exporter's 2s close budget (max(1, graceful 1 + force 1))
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION, decoratorLogger, new CloseBudget(300L, 2_000L))) {

            var exporter = new EventLogExporter(settings, fallback, fallback, readerFactory,
                    logger, metrics, context());
            runUntilHungThenStop(exporter, storage);

            // The storage gives up on the hung request only now, after close(): the spill is closed.
            storage.failHungWrites(new StorageException("request timed out after close"));
        }

        verify(decoratorLogger).error(contains("Spill buffer already closed"),
                any(Object.class), any(Object.class));
        assertEquals(0L, counterTotal("onec.log.events.lost"),
                "the cursor stays before the abandoned batch, so nothing is lost");
        assertEquals((long) M, discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
        assertEquals((long) K, storage.savedId(), "persisted cursor: " + storage.savedIds);
    }

    /**
     * Without the decorator an abandoned batch used to be confirmed and counted lost (before #126),
     * which released a cursor over a write whose fate was unknown. Now it holds the cursor like any
     * other abandoned batch, and the events are re-read.
     */
    @Test
    @Timeout(60)
    @DisplayName("Without the decorator an abandoned batch holds the cursor and is discarded in flight")
    void abandonedBatchWithoutDecoratorHoldsTheCursor() throws Exception {
        var storage = new ScriptedStorage(batch -> containsAbove(batch, K) ? storageHangs() : null);

        var exporter = new EventLogExporter(settings, storage, storage, readerFactory,
                logger, metrics, context());
        runUntilHungThenStop(exporter, storage);

        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals((long) M, discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
        assertEquals((long) K, storage.savedId(), "persisted cursor: " + storage.savedIds);
    }

    /**
     * The same abandoned batch without a cursor that survives the restart: nothing brings the events
     * back, so it is a genuine loss, counted once.
     */
    @Test
    @Timeout(60)
    @DisplayName("Without a persisted cursor an abandoned batch is lost")
    void abandonedBatchWithoutCursorIsLost() throws Exception {
        var storage = new ScriptedStorage(batch -> containsAbove(batch, K) ? storageHangs() : null);
        EventLogWriter cursorless = new EventLogWriter() {
            @Override
            public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
                return storage.writeEventLogDataAsync(entities);
            }

            @Override
            public void close() {
                // nothing to close
            }
        };

        var exporter = new EventLogExporter(settings, cursorless, null, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);
        await().atMost(15, SECONDS).until(() -> !storage.hungBatches.isEmpty());
        token.set(true);
        thread.join(20_000);
        exporter.close();

        assertEquals((long) M, counterTotal("onec.log.events.lost"));
        assertEquals(0L, counterTotal("onec.log.events.discarded"));
    }

    /**
     * Case 2. The writer thread outlives the forced budget inside a storage that blocks it (as
     * Logstash and the HTTP storages do until their socket timeouts) and gets its failure only after
     * {@code close()} closed the cursor persister. The confirmation can no longer move the cursor, so
     * the batch is re-read: {@code cursor_held}.
     */
    @Test
    @Timeout(60)
    @DisplayName("A loss confirmed after the persister closed is discarded as cursor_held")
    void lossConfirmedAfterThePersisterClosedIsDiscarded() throws Exception {
        var release = new CountDownLatch(1);
        var blocked = new AtomicBoolean();
        var storage = new ScriptedStorage(batch -> {
            if (!containsAbove(batch, K)) {
                return null;
            }
            blocked.set(true);
            awaitUninterruptibly(release);
            throw new StorageException("timed out after close");
        });

        var exporter = new EventLogExporter(settings, storage, storage, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);
        await().atMost(15, SECONDS).until(() -> blocked.get() && storage.savedId() == K);

        token.set(true);
        thread.join(20_000);   // graceful 1s, forced 1s: the writer thread ignores the interrupt
        exporter.close();      // the persister is closed now

        release.countDown();
        await().atMost(15, SECONDS).until(() ->
                discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD) + counterTotal("onec.log.events.lost") >= M);
        Thread.sleep(300); // let a second increment land, so the assertions below can catch it

        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals((long) M, discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD));
        assertEquals((long) K, storage.savedId(), "persisted cursor: " + storage.savedIds);
    }

    /**
     * Case 2, the narrow window: the confirmation lands while {@code close()} is still waiting for the
     * persister's final save. The tracker is not sealed yet, so the watermark moves past the batch —
     * but the persister no longer accepts it, and that is what decides: the cursor will not reach the
     * batch, so it is re-read, not lost.
     */
    @Test
    @Timeout(60)
    @DisplayName("A loss confirmed while the persister is closing is discarded as cursor_held")
    void lossConfirmedWhileThePersisterClosesIsDiscarded() throws Exception {
        var release = new CountDownLatch(1);
        var blocked = new AtomicBoolean();
        var saveGate = new CountDownLatch(1);
        var storage = new ScriptedStorage(batch -> {
            if (!containsAbove(batch, K)) {
                return null;
            }
            blocked.set(true);
            awaitUninterruptibly(release);
            throw new StorageException("timed out after close");
        });
        storage.saveGate = saveGate;

        var exporter = new EventLogExporter(settings, storage, storage, readerFactory,
                logger, metrics, context());
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);
        await().atMost(15, SECONDS).until(() -> blocked.get() && storage.saveRequested.get());

        token.set(true);
        thread.join(20_000);
        // The pipeline is already down, so close() goes straight to the persister, which closes and
        // then waits for its worker — held at the gate.
        Thread closer = new Thread(() -> {
            try {
                exporter.close();
            } catch (Exception _) {
                // irrelevant here
            }
        });
        closer.start();
        Thread.sleep(300);

        release.countDown();   // the writer thread confirms the batch while the persister is closing
        await().atMost(15, SECONDS).until(() ->
                discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD) + counterTotal("onec.log.events.lost") >= M);
        saveGate.countDown();
        closer.join(20_000);

        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals((long) M, discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD));
        assertEquals((long) K, storage.savedId(), "persisted cursor: " + storage.savedIds);
    }

    /**
     * Case 3, the session ends first. The batch neither the storage nor the spill buffer took sits
     * behind spilled batches that still hold the cursor. The stop comes before they are replayed, so
     * the cursor never reaches it and the next session re-reads it.
     */
    @Test
    @Timeout(60)
    @DisplayName("A loss behind a held spill is discarded when the session ends first")
    void lossBehindAHeldSpillIsDiscardedWhenTheSessionEndsFirst() throws Exception {
        var storageDown = new AtomicBoolean(true);
        var storage = new ScriptedStorage(spillWhileDown(storageDown));
        bulkAboveK = BULK_DATA;

        try (var spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 1, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> storageDown.get() ? CircuitBreaker.State.OPEN : CircuitBreaker.State.CLOSED,
                     1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {

            var exporter = new EventLogExporter(settings, fallback, fallback, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);
            await().atMost(15, SECONDS).until(() -> cursorPendingBatches() == 1);

            assertEquals(0L, counterTotal("onec.log.events.lost"),
                    "the cursor has not passed the batch yet, so it is not lost yet");

            token.set(true);
            thread.join(20_000);
            exporter.close();
        }

        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals((long) M, discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD));
        assertTrue(storage.savedIds.isEmpty(), "the spilled batches held the cursor: " + storage.savedIds);
    }

    /**
     * Case 3, the replay comes first. The same batch becomes lost exactly when the replay of the
     * spilled batches in front of it moves the cursor past it — and not a moment earlier.
     */
    @Test
    @Timeout(60)
    @DisplayName("A loss behind a held spill is counted when the replay moves the cursor past it")
    void lossBehindAHeldSpillCountsWhenTheCursorPassesIt() throws Exception {
        var storageDown = new AtomicBoolean(true);
        var storage = new ScriptedStorage(spillWhileDown(storageDown));
        bulkAboveK = BULK_DATA;

        try (var spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 1, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> storageDown.get() ? CircuitBreaker.State.OPEN : CircuitBreaker.State.CLOSED,
                     1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {

            var exporter = new EventLogExporter(settings, fallback, fallback, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);
            await().atMost(15, SECONDS).until(() -> cursorPendingBatches() == 1);

            assertEquals(0L, counterTotal("onec.log.events.lost"),
                    "the cursor has not passed the batch yet, so it is not lost yet");

            storageDown.set(false);
            await().atMost(15, SECONDS).until(() -> storage.savedId() == K + M);
            assertEquals((long) M, counterTotal("onec.log.events.lost"),
                    "the replay moved the cursor past the batch: now it is lost");

            token.set(true);
            thread.join(20_000);
            exporter.close();
        }

        assertEquals((long) M, counterTotal("onec.log.events.lost"), "counted once");
        assertEquals(0L, discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD));
    }

    /**
     * An {@link Error} thrown by the storage synchronously breaks the session's writing (ADR-0013): the
     * session fails on its own, and the batch the writer died on is abandoned, not lost — the cursor
     * stays before it and the next session re-reads it. Before #134 the batch was confirmed with its
     * events as lost, and the writer thread died silently while the session stayed alive.
     */
    @Test
    @Timeout(60)
    @DisplayName("A synchronous Error fails the session and leaves the batch for the next one")
    void synchronousErrorFailsTheSessionAndLeavesTheBatchForTheNextOne() throws Exception {
        var storage = new ScriptedStorage(batch -> {
            if (containsAbove(batch, K)) {
                throw new Error("thrown by the storage itself");
            }
            return null;
        });

        var exporter = new EventLogExporter(settings, storage, storage, readerFactory,
                logger, metrics, context());
        var failure = new AtomicReference<Throwable>();
        Thread thread = startCapturing(exporter, new AtomicBoolean(false), failure);
        thread.join(20_000);   // nobody stops it: the session has to end by itself
        exporter.close();

        assertFalse(thread.isAlive(), "the session ended by itself");
        assertTrue(failure.get() instanceof EventLogExporterException, "the session failed: " + failure.get());
        assertEquals("thrown by the storage itself", requireNonNull(failure.get().getCause()).getMessage());
        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals((long) M, discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
        assertEquals((long) K, storage.savedId(), "persisted cursor: " + storage.savedIds);
    }

    /**
     * Eviction, nothing in front. A spilled batch is not lost while its file is in the buffer; once
     * the file is gone (TTL, size — or anything else: the coordinator only sees that it vanished),
     * the replay pass confirms it with its events as lost, and the cursor moves past it at once.
     */
    @Test
    @Timeout(60)
    @DisplayName("An evicted spill file with nothing in front is lost as the cursor moves past it")
    void evictedSpillIsLostWhenTheCursorMovesPastIt() throws Exception {
        var storage = new ScriptedStorage(batch -> containsAbove(batch, K)
                ? CompletableFuture.failedFuture(new StorageException("storage down")) : null);

        try (var spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> CircuitBreaker.State.OPEN, 1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {

            var exporter = new EventLogExporter(settings, fallback, fallback, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);
            await().atMost(15, SECONDS).until(() ->
                    storage.savedId() == K && spillWriter.listSpillFiles().size() == 1);

            assertEquals(0L, counterTotal("onec.log.events.lost"),
                    "a batch in the spill buffer is not lost");

            evict(spillWriter, spillWriter.listSpillFiles().getFirst());
            await().atMost(15, SECONDS).until(() -> storage.savedId() == K + M);
            assertEquals((long) M, counterTotal("onec.log.events.lost"),
                    "the eviction moved the cursor past the batch: now it is lost");

            token.set(true);
            thread.join(20_000);
            exporter.close();
        }

        assertEquals((long) M, counterTotal("onec.log.events.lost"), "counted once");
        assertEquals(0L, discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD));
    }

    /**
     * Eviction behind a held batch, the session ends first. The evicted batch is confirmed with its
     * events as lost, but an earlier spilled batch, not yet replayed, still holds the cursor. The stop
     * comes before the replay, so the cursor never reaches the evicted batch: re-read, not lost.
     */
    @Test
    @Timeout(60)
    @DisplayName("An evicted spill file behind a held one is discarded when the session ends first")
    void evictedSpillBehindAHeldOneIsDiscardedWhenTheSessionEndsFirst() throws Exception {
        var storageDown = new AtomicBoolean(true);
        var storage = new ScriptedStorage(spillWhileDown(storageDown));

        try (var spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> storageDown.get() ? CircuitBreaker.State.OPEN : CircuitBreaker.State.CLOSED,
                     1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {

            var exporter = new EventLogExporter(settings, fallback, fallback, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);
            await().atMost(15, SECONDS).until(() -> spillFileAbove(spillWriter, K) != null);

            evict(spillWriter, requireNonNull(spillFileAbove(spillWriter, K)));
            await().atMost(15, SECONDS).until(() -> cursorPendingBatches() == 1);
            assertEquals(0L, counterTotal("onec.log.events.lost"),
                    "the cursor has not passed the evicted batch yet, so it is not lost yet");

            token.set(true);
            thread.join(20_000);
            exporter.close();
        }

        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals((long) M, discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD));
        assertTrue(storage.savedIds.isEmpty(), "the spilled batch held the cursor: " + storage.savedIds);
    }

    /**
     * Eviction behind a held batch, the replay comes first. The evicted batch becomes lost exactly when
     * the replay of the batch in front of it moves the cursor past it — and not a moment earlier.
     */
    @Test
    @Timeout(60)
    @DisplayName("An evicted spill file behind a held one is lost when the replay moves the cursor past it")
    void evictedSpillBehindAHeldOneIsLostWhenTheReplayMovesTheCursorPastIt() throws Exception {
        var storageDown = new AtomicBoolean(true);
        var storage = new ScriptedStorage(spillWhileDown(storageDown));

        try (var spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> storageDown.get() ? CircuitBreaker.State.OPEN : CircuitBreaker.State.CLOSED,
                     1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {

            var exporter = new EventLogExporter(settings, fallback, fallback, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);
            await().atMost(15, SECONDS).until(() -> spillFileAbove(spillWriter, K) != null);

            evict(spillWriter, requireNonNull(spillFileAbove(spillWriter, K)));
            await().atMost(15, SECONDS).until(() -> cursorPendingBatches() == 1);
            assertEquals(0L, counterTotal("onec.log.events.lost"),
                    "the cursor has not passed the evicted batch yet, so it is not lost yet");

            storageDown.set(false);
            await().atMost(15, SECONDS).until(() -> storage.savedId() == K + M);
            assertEquals((long) M, counterTotal("onec.log.events.lost"),
                    "the replay moved the cursor past the evicted batch: now it is lost");

            token.set(true);
            thread.join(20_000);
            exporter.close();
        }

        assertEquals((long) M, counterTotal("onec.log.events.lost"), "counted once");
        assertEquals(0L, discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD));
    }

    /**
     * A released file — its move to quarantine let the cursor go past its events, so it is their only
     * copy — is lost when it is deleted, and the session's exporter counts it, whichever session it
     * was released in (ADR-0008). Here the TTL deletes one left over from an earlier session.
     */
    @Test
    @Timeout(60)
    @DisplayName("Deleting a released spill file counts its events as lost, through the exporter")
    void deletedReleasedSpillIsLostThroughTheExporter() throws Exception {
        var storage = new ScriptedStorage(_ -> null);
        Path spillDir = tempDir.resolve("spill");

        try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> CircuitBreaker.State.CLOSED, 1, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {

            var exporter = new EventLogExporter(settings, fallback, fallback, readerFactory,
                    logger, metrics, context());
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startInBackground(exporter, token);
            await().atMost(15, SECONDS).until(() -> storage.savedId() == K + M);

            // Older than the 72h TTL; the 3 events are the 3 non-blank lines.
            long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(100);
            Path quarantine = Files.createDirectories(spillDir.resolve("quarantine"));
            Path released = Files.writeString(quarantine.resolve("spill-" + old + "-1-released.jsonl"),
                    "{}\n{}\n{}\n");
            await().atMost(15, SECONDS).until(() -> !Files.exists(released));
            await().atMost(5, SECONDS).until(() -> counterTotal("onec.log.events.lost") == 3L);

            token.set(true);
            thread.join(20_000);
            exporter.close();
        }

        assertEquals(3L, counterTotal("onec.log.events.lost"), "counted once");
    }

    // --- helpers -----------------------------------------------------------------------------------

    /**
     * Data for {@link #bulkAboveK}: five events of 300 KB make a 1.5 MB batch, which a 1 MB spill buffer
     * refuses, while the events up to K are small and fit. An {@code Error} used to stand in for the
     * refusal; since #134 it fails the session instead (ADR-0013).
     */
    private static final String BULK_DATA = "x".repeat(300 * 1024);

    /** While the storage is down every batch fails with a spillable error; afterwards all go through. */
    private static Function<List<EventLogItem>, @Nullable CompletableFuture<Void>> spillWhileDown(
            AtomicBoolean storageDown) {
        return _ -> storageDown.get()
                ? CompletableFuture.failedFuture(new StorageException("storage down"))
                : null;
    }

    /**
     * The spill file holding the events above {@code id}, or {@code null} while there is none. Batches
     * before it may take any number of files: how the reader's events fall into batches there is not
     * pinned.
     */
    private static @Nullable Path spillFileAbove(DiskSpillWriter spillWriter, long id) throws Exception {
        for (Path file : spillWriter.listSpillFiles()) {
            if (containsAbove(spillWriter.read(file), id)) {
                return file;
            }
        }
        return null;
    }

    /**
     * Takes the file out of the buffer the way an eviction does, as far as the session can tell: it is
     * no longer on disk. What deletes it is the buffer's business ({@code DiskSpillWriterTest}).
     */
    private static void evict(DiskSpillWriter spillWriter, Path spillFile) throws Exception {
        spillWriter.delete(spillFile);
    }

    private void runUntilHungThenStop(EventLogExporter exporter, ScriptedStorage storage)
            throws Exception {
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startInBackground(exporter, token);
        await().atMost(15, SECONDS).until(() -> !storage.hungBatches.isEmpty());
        await().atMost(15, SECONDS).until(() -> storage.savedId() == K);

        token.set(true);
        thread.join(20_000);   // graceful 1s → forced → interrupt → abandoned
        exporter.close();

        List<EventLogItem> hung = storage.hungBatches.getFirst();
        assertEquals(1, storage.hungBatches.size(), "exactly one batch hung: " + storage.hungBatches);
        assertEquals(K + 1L, hung.getFirst().getId());
        assertEquals(M, hung.size());
    }

    private static CompletableFuture<Void> storageHangs() {
        return new CompletableFuture<>();
    }

    private static boolean containsAbove(List<EventLogItem> batch, long id) {
        return batch.stream().anyMatch(i -> i.getId() > id);
    }

    /** Blocks like socket I/O does: an interrupt neither ends the wait nor is lost. */
    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Storage with an in-memory persisted cursor. {@code script} decides each write: {@code null}
     * accepts it; a future, or a throw, is its outcome. A future that never completes is a hung write,
     * failed later by {@link #failHungWrites}. The batch holding id K is answered only once K+1..K+M
     * are queued. {@link #close()} deliberately does not settle in-flight writes.
     */
    private final class ScriptedStorage
            implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter {

        private final Function<List<EventLogItem>, @Nullable CompletableFuture<Void>> script;
        private final AtomicReference<EventLogPosition> saved = new AtomicReference<>();
        final List<Long> savedIds = new CopyOnWriteArrayList<>();
        final List<List<EventLogItem>> hungBatches = new CopyOnWriteArrayList<>();
        private final List<CompletableFuture<Void>> hungFutures = new CopyOnWriteArrayList<>();
        /** When set, every cursor save completes only once the gate opens. */
        volatile @Nullable CountDownLatch saveGate;
        final AtomicBoolean saveRequested = new AtomicBoolean();

        ScriptedStorage(Function<List<EventLogItem>, @Nullable CompletableFuture<Void>> script) {
            this.script = script;
        }

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            List<EventLogItem> batch = List.copyOf(entities);
            if (batch.stream().anyMatch(i -> i.getId() == K) && sawK.getCount() > 0) {
                sawK.countDown();
                awaitQueued();
            }
            CompletableFuture<Void> outcome = script.apply(batch);
            if (outcome == null) {
                return CompletableFuture.completedFuture(null);
            }
            if (!outcome.isDone()) {
                hungFutures.add(outcome);
                hungBatches.add(batch);
            }
            return outcome;
        }

        /** Holds the batch with id K until the reader was asked past K+M: K+1..K+M are all queued. */
        private void awaitQueued() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (readCount.get() <= K + M && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        void failHungWrites(Throwable failure) {
            hungFutures.forEach(f -> f.completeExceptionally(failure));
        }

        long savedId() {
            EventLogPosition p = saved.get();
            return p == null ? -1 : p.getId();
        }

        @Override
        public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
            saveRequested.set(true);
            CountDownLatch gate = saveGate;
            if (gate == null) {
                record(position);
                return CompletableFuture.completedFuture(null);
            }
            return CompletableFuture.runAsync(() -> {
                awaitUninterruptibly(gate);
                record(position);
            });
        }

        private void record(EventLogPosition position) {
            saved.set(position);
            savedIds.add(position.getId());
        }

        @Override
        public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
            return CompletableFuture.completedFuture(saved.get());
        }

        @Override
        public void close() {
            // a storage whose in-flight request is bounded by its own (longer) timeout, not by close()
        }
    }

    private static ExportContext context() {
        return new ExportContext("exp-126", "TestDB", "00000001.lgp", StorageType.CLICKHOUSE);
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

    /** Like {@link #startInBackground}, but keeps what {@code start} threw. */
    private static Thread startCapturing(EventLogExporter exporter, AtomicBoolean token,
                                         AtomicReference<Throwable> thrown) {
        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception e) {
                thrown.set(e);
            }
        });
        thread.start();
        return thread;
    }

    private long cursorPendingBatches() {
        Gauge gauge = registry.find("onec.log.cursor.pending.batches").gauge();
        return gauge == null ? -1 : (long) gauge.value();
    }

    private long discarded(String reason) {
        return (long) registry.find("onec.log.events.discarded").tag("reason", reason).counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    private long counterTotal(String name) {
        return (long) registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }
}
