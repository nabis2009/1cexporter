package com.onec.log.exporter.cursor;

import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

@Timeout(15)
class CursorWatermarkPersisterTest {

    private static final Duration SAVE_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration RETRY_DELAY = Duration.ofMillis(50);
    private static final Duration WARN_INTERVAL = Duration.ofSeconds(30);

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

    @Test
    void closeIsIdempotent() {
        persister = create(p -> CompletableFuture.completedFuture(null));
        persister.close();
        assertThatCode(() -> persister.close()).doesNotThrowAnyException();
    }
}
