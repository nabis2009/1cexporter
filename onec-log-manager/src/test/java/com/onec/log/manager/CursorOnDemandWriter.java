package com.onec.log.manager;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogWriter;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;

import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Хранилище, чьё чтение курсора завершает тест: каждое чтение отдаёт ему незавершённое будущее
 * через {@link #nextRead()}. Позицию не пишет — сохранение курсора тесту не нужно.
 *
 * <p>Экземпляр можно отдать всем сессиям — тогда чтения выдаются тесту в том порядке, в котором
 * сессии их начали, — или каждой сессии свой, чтобы чтения разных сессий не путались.
 *
 * <p>Закрытие тест может задержать ({@link #holdClose()}): сессия закрывает хранилище, уже выйдя из
 * чтения журнала, но ещё до возврата в менеджер, — так тест держит её в этом промежутке.
 */
final class CursorOnDemandWriter implements EventLogWriter, EventLogPositionReader {

    private final BlockingQueue<CompletableFuture<EventLogPosition>> reads = new LinkedBlockingQueue<>();
    private final CountDownLatch closeStarted = new CountDownLatch(1);
    private volatile @Nullable CountDownLatch closeGate;

    @Override
    public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        CompletableFuture<EventLogPosition> read = new CompletableFuture<>();
        reads.add(read);
        return read;
    }

    /** Чтение курсора, которое сессия выдала и ждёт; падает, если сессия его не выдала. */
    CompletableFuture<EventLogPosition> nextRead() throws InterruptedException {
        CompletableFuture<EventLogPosition> read = reads.poll(10, TimeUnit.SECONDS);
        assertNotNull(read, "сессия обязана начать с чтения курсора");
        return read;
    }

    /** Чтение курсора, если сессия выдала его за {@code within}; иначе {@code null}. */
    @Nullable CompletableFuture<EventLogPosition> pollRead(Duration within) throws InterruptedException {
        return reads.poll(within.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Закрытие будет ждать {@link #releaseClose()} — не дольше 10 с, чтобы тест не повис. */
    void holdClose() {
        closeGate = new CountDownLatch(1);
    }

    void releaseClose() {
        CountDownLatch gate = closeGate;
        if (gate != null) {
            gate.countDown();
        }
    }

    /** Ждёт, пока сессия начнёт закрывать хранилище. */
    void awaitCloseStarted() throws InterruptedException {
        assertTrue(closeStarted.await(10, TimeUnit.SECONDS), "сессия обязана дойти до закрытия хранилища");
    }

    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void close() throws InterruptedException {
        // Закрывать нечего — только задержать, если тест попросил.
        closeStarted.countDown();
        CountDownLatch gate = closeGate;
        if (gate != null) {
            gate.await(10, TimeUnit.SECONDS);
        }
    }
}
