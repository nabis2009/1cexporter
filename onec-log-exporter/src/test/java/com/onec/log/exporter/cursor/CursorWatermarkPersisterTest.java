package com.onec.log.exporter.cursor;

import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogPosition;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;
import org.slf4j.Logger;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Timeout(15)
class CursorWatermarkPersisterTest {

    private static final Duration SAVE_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration RETRY_DELAY = Duration.ofMillis(50);
    private static final Duration WARN_INTERVAL = Duration.ofSeconds(30);
    private static final String LINKAGE = "Could not initialize class com.example.Codec";
    /** The line a persister without a session to fail writes on its death. */
    private static final String DEATH_LINE =
            "Cursor watermark persister for {} stopped; watermarks are no longer persisted";

    private CursorWatermarkPersister persister;

    @AfterEach
    void tearDown() {
        if (persister != null) {
            persister.close();
        }
    }

    private static EventLogPosition position(long id) {
        return new EventLogPosition("test.lgp", id * 100, id * 10, id);
    }

    private CursorWatermarkPersister create(EventLogPositionWriter writer) {
        return new CursorWatermarkPersister(writer, "test", SAVE_TIMEOUT, RETRY_DELAY, WARN_INTERVAL, null);
    }

    private CursorWatermarkPersister create(EventLogPositionWriter writer, ExportMetrics metrics) {
        return new CursorWatermarkPersister(writer, "test", SAVE_TIMEOUT, RETRY_DELAY, WARN_INTERVAL, null, metrics);
    }

    private CursorWatermarkPersister create(EventLogPositionWriter writer, ExportMetrics metrics, Logger logger) {
        return new CursorWatermarkPersister(writer, "test", SAVE_TIMEOUT, RETRY_DELAY, WARN_INTERVAL, logger, metrics);
    }

    /**
     * Waits until the persister turns a new watermark away — what a dead one does. Each poll offers a
     * newer id: one the persister accepted would be covered, and a covered offer answers {@code true}
     * even after death.
     *
     * <p>Exceptions escaping other threads are left alone: before #138 the worker died of an uncaught
     * one, and Awaitility would fail the wait with it instead of with the condition this checks.
     */
    private static void awaitTurnsNewWatermarksAway(CursorWatermarkPersister persister, long firstId) {
        AtomicLong next = new AtomicLong(firstId);
        await().atMost(5, TimeUnit.SECONDS).dontCatchUncaughtExceptions()
                .until(() -> !persister.offer(position(next.getAndIncrement())));
    }

    /** Throws {@code failure} — checked or not — from a method that declares nothing. */
    @SuppressWarnings("unchecked")
    private static <T extends Throwable, R> R sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
    }

    private static double cursorFailures(SimpleMeterRegistry registry) {
        Counter counter = registry.find("onec.log.cursor.failures").tag("destination", "test").counter();
        return counter == null ? 0.0 : counter.count();
    }

    @Test
    void persistsOfferedWatermark() {
        List<Long> saved = new CopyOnWriteArrayList<>();
        persister = create(p -> {
            saved.add(p.getId());
            return CompletableFuture.completedFuture(null);
        });

        persister.offer(position(7));

        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 7);
        assertThat(saved).containsExactly(7L);
    }

    @Test
    void coalescesToLatestWhileSaveInFlight() throws Exception {
        CountDownLatch firstSaveStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Long> saved = new CopyOnWriteArrayList<>();
        persister = create(p -> {
            saved.add(p.getId());
            if (p.getId() == 1) {
                firstSaveStarted.countDown();
                return CompletableFuture.runAsync(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            return CompletableFuture.completedFuture(null);
        });

        persister.offer(position(1));
        assertThat(firstSaveStarted.await(5, TimeUnit.SECONDS)).isTrue();
        // Arrive while the first save is in flight: only the newest must be persisted.
        persister.offer(position(2));
        persister.offer(position(3));
        release.countDown();

        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 3);
        assertThat(saved).containsExactly(1L, 3L);
    }

    @Test
    void retriesFailedSaveUntilSuccess() {
        AtomicInteger attempts = new AtomicInteger();
        persister = create(p -> {
            if (attempts.incrementAndGet() < 3) {
                return CompletableFuture.failedFuture(new RuntimeException("storage down"));
            }
            return CompletableFuture.completedFuture(null);
        });

        persister.offer(position(5));

        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 5);
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    void closeFlushesPendingWatermark() {
        AtomicBoolean storageUp = new AtomicBoolean(false);
        AtomicInteger attempts = new AtomicInteger();
        persister = create(p -> {
            attempts.incrementAndGet();
            return storageUp.get()
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.failedFuture(new RuntimeException("storage down"));
        });

        persister.offer(position(9));
        await().atMost(5, TimeUnit.SECONDS).until(() -> attempts.get() >= 1);

        storageUp.set(true);
        persister.close();

        assertThat(persister.lastPersistedId()).isEqualTo(9);
    }

    @Test
    void ignoresStaleOffers() {
        List<Long> saved = new CopyOnWriteArrayList<>();
        persister = create(p -> {
            saved.add(p.getId());
            return CompletableFuture.completedFuture(null);
        });

        persister.offer(position(4));
        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 4);

        persister.offer(position(2));
        persister.offer(position(4));

        // A newer offer proves the stale ones were not queued behind it.
        persister.offer(position(6));
        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 6);
        assertThat(saved).containsExactly(4L, 6L);
    }

    /**
     * GitLab #48. The stale offer must be rejected while a newer save is still in flight — that is
     * the window where {@code pending} is already null and {@code lastPersistedId} still holds the
     * previous value, so a guard built from those two fields alone accepts it.
     *
     * <p>Detection is a <em>negative</em> latch on purpose. Following the stale offer with a newer
     * one and asserting on the saved list does not work: the main thread almost always wins the
     * race against the worker, the newer offer evicts the stale one from {@code pending}, and the
     * test passes on the broken code.
     */
    @Test
    void rejectsStaleOfferArrivingWhileNewerSaveIsInFlight() throws Exception {
        CountDownLatch newerSaveStarted = new CountDownLatch(1);
        CountDownLatch releaseNewerSave = new CountDownLatch(1);
        CountDownLatch staleSaveAttempted = new CountDownLatch(1);
        List<Long> saved = new CopyOnWriteArrayList<>();
        persister = create(p -> {
            saved.add(p.getId());
            if (p.getId() == 30) {
                newerSaveStarted.countDown();
                return CompletableFuture.runAsync(() -> {
                    try {
                        releaseNewerSave.await();
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            if (p.getId() == 20) {
                // Only a rollback reaches here. Matching on the exact id rather than "< 30" keeps
                // the save of 10 from tripping the latch.
                staleSaveAttempted.countDown();
            }
            return CompletableFuture.completedFuture(null);
        });

        // Durable watermark first, so 20 is genuinely newer than persisted and older than in flight.
        persister.offer(position(10));
        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 10);

        persister.offer(position(30));
        assertThat(newerSaveStarted.await(5, TimeUnit.SECONDS)).isTrue();

        persister.offer(position(20));
        releaseNewerSave.countDown();

        // Deliberately not awaiting lastPersistedId == 30 first: on the broken code it goes
        // 30 -> 20 within microseconds, so that await would itself be racy.
        assertThat(staleSaveAttempted.await(500, TimeUnit.MILLISECONDS))
                .as("stale watermark 20 must never be written after 30")
                .isFalse();
        assertThat(saved).containsExactly(10L, 30L);
        assertThat(persister.lastPersistedId()).isEqualTo(30L);
    }

    /**
     * Guard against over-rejection: the in-flight id must not block a genuinely newer watermark.
     *
     * <p>Passes on the broken code too, by design — there the stale offer is simply evicted by the
     * newer one. It is a companion to {@link #rejectsStaleOfferArrivingWhileNewerSaveIsInFlight},
     * not a second regression test for #48.
     */
    @Test
    void acceptsNewerOfferAfterRejectingStaleOneInFlight() throws Exception {
        CountDownLatch saveStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Long> saved = new CopyOnWriteArrayList<>();
        persister = create(p -> {
            saved.add(p.getId());
            if (p.getId() == 30) {
                saveStarted.countDown();
                return CompletableFuture.runAsync(() -> {
                    try {
                        release.await();
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            return CompletableFuture.completedFuture(null);
        });

        persister.offer(position(30));
        assertThat(saveStarted.await(5, TimeUnit.SECONDS)).isTrue();
        persister.offer(position(20)); // stale: dropped
        persister.offer(position(40)); // newer: must still be accepted
        release.countDown();

        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 40);
        assertThat(saved).containsExactly(30L, 40L);
    }

    /**
     * The exporter counts a batch's loss when the watermark that passes it reaches the durable cursor,
     * and as re-read when it no longer can (ADR-0012) — so {@code offer} must tell those apart. A stale
     * offer still counts as reaching it, after close too: a newer watermark accepted earlier already
     * covers the batch.
     */
    @Test
    void offerReportsWhetherTheWatermarkCanStillReachTheCursor() {
        persister = create(p -> CompletableFuture.completedFuture(null));

        assertThat(persister.offer(position(5))).as("a new watermark while open").isTrue();
        assertThat(persister.offer(position(3))).as("a stale one, covered by the newer").isTrue();

        persister.close();

        assertThat(persister.offer(position(9))).as("after close nothing new moves the cursor").isFalse();
        assertThat(persister.offer(position(1)))
                .as("a stale one is still covered by what was accepted before close — writer threads "
                        + "offer out of order, and its loss has passed the cursor")
                .isTrue();
    }

    @Test
    void offerDoesNotBlockOnHungStorage() {
        CountDownLatch saveStarted = new CountDownLatch(1);
        persister = create(p -> {
            saveStarted.countDown();
            return new CompletableFuture<>(); // never completes; bounded by SAVE_TIMEOUT
        });

        persister.offer(position(1));
        await().atMost(5, TimeUnit.SECONDS).until(() -> saveStarted.getCount() == 0);

        long start = System.nanoTime();
        persister.offer(position(2));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsedMs).isLessThan(500);
    }

    // --- #51: onec.log.cursor.failures counts failed save attempts.

    @Test
    void failedSaveIncrementsCursorFailureCounter() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        persister = create(p -> CompletableFuture.failedFuture(new RuntimeException("storage down")),
                new ExportMetrics(registry));

        persister.offer(position(1));

        await().atMost(5, TimeUnit.SECONDS).until(() -> cursorFailures(registry) >= 1.0);
        assertThat(registry.find("onec.log.cursor.failures").tag("destination", "test").counter())
                .as("the series must carry the destination tag")
                .isNotNull();
    }

    /** Pins the chosen semantics: attempts, not lost watermarks — two failed tries then success = 2. */
    @Test
    void everyRetryAttemptIsCounted() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AtomicInteger attempts = new AtomicInteger();
        persister = create(p -> attempts.incrementAndGet() < 3
                        ? CompletableFuture.failedFuture(new RuntimeException("storage down"))
                        : CompletableFuture.completedFuture(null),
                new ExportMetrics(registry));

        persister.offer(position(5));

        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 5);
        assertThat(cursorFailures(registry)).isEqualTo(2.0);
    }

    @Test
    void saveTimeoutIsCountedAsFailure() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        persister = new CursorWatermarkPersister(p -> new CompletableFuture<>(), "test",
                Duration.ofMillis(100), RETRY_DELAY, WARN_INTERVAL, null, new ExportMetrics(registry));

        persister.offer(position(1));

        await().atMost(5, TimeUnit.SECONDS).until(() -> cursorFailures(registry) >= 1.0);
    }

    // --- #138: the worker leaving its loop other than by close is the persister's death.

    /**
     * A synchronous {@link Error} from the save kills the worker. The persister then turns new
     * watermarks away, so the exporter holds what is confirmed afterwards instead of counting it lost,
     * while a watermark it accepted before stays covered. The death is not a failed save attempt.
     *
     * <p>Red on develop: the worker died with a trace in {@code System.err} only, and {@code offer}
     * kept answering {@code true}.
     */
    @Test
    void synchronousErrorKillsThePersister() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        persister = create(p -> {
            throw new NoClassDefFoundError(LINKAGE);
        }, new ExportMetrics(registry));

        assertThat(persister.offer(position(10))).as("accepted while the worker lives").isTrue();

        awaitTurnsNewWatermarksAway(persister, 11);
        assertThat(persister.offer(position(10))).as("covered by what was accepted before the death").isTrue();
        assertThat(cursorFailures(registry)).as("a death is not a failed attempt").isEqualTo(0.0);

        long start = System.nanoTime();
        persister.close();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1_000);
    }

    /**
     * An {@link Error} the save reports through its future kills the worker as a thrown one does — new
     * watermarks turned away, the accepted one still covered, {@code close} at once — and is neither
     * retried nor counted (ADR-0015). Red on develop: retried and counted every attempt.
     */
    @Test
    void errorReportedByTheFutureKillsThePersister() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AtomicInteger attempts = new AtomicInteger();
        persister = create(p -> {
            attempts.incrementAndGet();
            return CompletableFuture.failedFuture(new NoClassDefFoundError(LINKAGE));
        }, new ExportMetrics(registry));

        assertThat(persister.offer(position(1))).as("accepted while the worker lives").isTrue();

        awaitTurnsNewWatermarksAway(persister, 2);
        assertThat(persister.offer(position(1))).as("covered by what was accepted before the death").isTrue();
        assertThat(cursorFailures(registry)).as("a death is not a failed attempt").isEqualTo(0.0);
        assertThat(attempts.get()).as("an Error is not retried").isEqualTo(1);

        long start = System.nanoTime();
        persister.close();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1_000);
    }

    /**
     * An {@link Error} a storage wrapped in an exception of its own — Elasticsearch and OpenSearch do
     * — is that storage's failed attempt, counted and retried, as in a write (GitLab #129). Pins the
     * boundary of {@code RetryStrategy#reportedError}: green on develop too.
     */
    @Test
    void errorWrappedByTheStorageIsAFailedAttempt() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        persister = create(p -> CompletableFuture.failedFuture(new StorageException(
                "Failed to save event log position to Elasticsearch", new NoClassDefFoundError(LINKAGE))),
                new ExportMetrics(registry));

        persister.offer(position(1));

        await().atMost(5, TimeUnit.SECONDS).until(() -> cursorFailures(registry) >= 2.0);
        assertThat(persister.offer(position(2))).as("still alive, still accepting").isTrue();
    }

    /**
     * A checked exception the save throws without declaring it — {@code @SneakyThrows}, Kotlin — is
     * the storage's failed attempt like any exception it reports: counted and retried, and the
     * persister lives on. Only an {@code InterruptedException} and an {@code Error} kill it. Pins the
     * catch of a save attempt: green on develop too.
     */
    @Test
    void undeclaredCheckedExceptionIsAFailedAttempt() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        persister = create(p -> sneakyThrow(new IOException("cursor file locked")), new ExportMetrics(registry));

        persister.offer(position(1));

        await().atMost(5, TimeUnit.SECONDS).until(() -> cursorFailures(registry) >= 2.0);
        assertThat(persister.offer(position(2))).as("still alive, still accepting").isTrue();
    }

    /**
     * A logger that throws while reporting a failed attempt kills the worker, as anything escaping the
     * loop does. The attempt is counted first, so the metric survives the logger. Red on develop: the
     * worker died silently and {@code offer} kept answering {@code true}.
     */
    @Test
    void loggerFailureKillsThePersister() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Logger throwingOnWarn = mock(Logger.class, invocation -> {
            if (invocation.getMethod().getName().equals("warn")) {
                throw new IllegalStateException("appender broke");
            }
            return Mockito.RETURNS_DEFAULTS.answer(invocation);
        });
        persister = create(p -> CompletableFuture.failedFuture(new RuntimeException("storage down")),
                new ExportMetrics(registry), throwingOnWarn);

        persister.offer(position(1));

        awaitTurnsNewWatermarksAway(persister, 2);
        assertThat(cursorFailures(registry)).as("counted before the logger threw").isEqualTo(1.0);
    }

    /**
     * Nothing interrupts the worker on close — close only waits for it — so an interrupt comes from
     * code running on the worker, here the save itself, and the persister dies of it. It is not a
     * failed attempt. Red on develop: the worker left its loop silently, and {@code offer} kept
     * answering {@code true}.
     */
    @Test
    void interruptKillsThePersisterAndIsNotCounted() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        persister = create(p -> {
            Thread.currentThread().interrupt();
            return new CompletableFuture<>();
        }, new ExportMetrics(registry));

        persister.offer(position(1));

        awaitTurnsNewWatermarksAway(persister, 2);
        assertThat(cursorFailures(registry)).as("an interrupt is not a storage failure").isEqualTo(0.0);
    }

    /**
     * A persister without a session to fail logs its death as ERROR with the stack trace — here on the
     * final attempt after close, when a watermark was still pending. Red on develop: no line at all.
     */
    @Test
    void deathOfTheFinalAttemptIsLoggedWithTheStackTrace() throws InterruptedException {
        Logger logger = mock(Logger.class);
        CompletableFuture<Void> firstSave = new CompletableFuture<>();
        CountDownLatch firstSaveStarted = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        persister = create(p -> {
            if (calls.incrementAndGet() == 1) {
                firstSaveStarted.countDown();
                return firstSave;
            }
            throw new NoClassDefFoundError(LINKAGE);
        }, null, logger);

        persister.offer(position(1));
        await().atMost(5, TimeUnit.SECONDS).until(() -> firstSaveStarted.getCount() == 0);
        persister.offer(position(2));
        Thread closer = Thread.ofVirtual().start(persister::close);
        awaitTurnsNewWatermarksAway(persister, 3); // close has begun
        firstSave.completeExceptionally(new RuntimeException("storage down"));
        closer.join(10_000);

        verify(logger, timeout(5_000)).error(eq(DEATH_LINE), eq("test"), isA(NoClassDefFoundError.class));
    }

    /**
     * The death is reported with the {@link Error} itself, not the {@code ExecutionException} it
     * arrived in — the session's message names it — and once, close afterwards included. Seen through
     * the line of a persister without a session: its listener is the one a session's would be told
     * with. Red on develop: the {@code Error} was a failed attempt, retried, and no line came.
     */
    @Test
    void deathIsReportedWithTheErrorItselfOnce() {
        Logger logger = mock(Logger.class);
        persister = create(p -> CompletableFuture.failedFuture(new NoClassDefFoundError(LINKAGE)), null, logger);

        persister.offer(position(1));

        verify(logger, timeout(5_000)).error(eq(DEATH_LINE), eq("test"), isA(NoClassDefFoundError.class));
        persister.close();
        verify(logger, times(1)).error(eq(DEATH_LINE), any(), any());
    }

    @Test
    void nullMetricsKeepsPersisterWorking() {
        AtomicInteger attempts = new AtomicInteger();
        persister = create(p -> attempts.incrementAndGet() < 2
                        ? CompletableFuture.failedFuture(new RuntimeException("storage down"))
                        : CompletableFuture.completedFuture(null),
                null);

        persister.offer(position(7));

        await().atMost(5, TimeUnit.SECONDS).until(() -> persister.lastPersistedId() == 7);
    }

    @Test
    void closeIsIdempotent() {
        persister = create(p -> CompletableFuture.completedFuture(null));
        persister.close();
        assertThatCode(() -> persister.close()).doesNotThrowAnyException();
    }
}
