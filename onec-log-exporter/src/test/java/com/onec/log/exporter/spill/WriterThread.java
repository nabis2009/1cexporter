package com.onec.log.exporter.spill;

import com.onec.log.model.EventLogItem;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Поток записи экспортёра в миниатюре: отдаёт батч декоратору и запоминает исход записи и флаг
 * прерывания, с которым запись вернула потоку управление.
 */
public final class WriterThread {

    private final Thread thread;
    private final AtomicReference<CompletableFuture<Void>> outcome;
    private final AtomicBoolean interruptedAfterWrite;

    private WriterThread(Thread thread, AtomicReference<CompletableFuture<Void>> outcome,
                         AtomicBoolean interruptedAfterWrite) {
        this.thread = thread;
        this.outcome = outcome;
        this.interruptedAfterWrite = interruptedAfterWrite;
    }

    public static WriterThread start(FallbackEventLogWriter fallback, List<EventLogItem> items) {
        var outcome = new AtomicReference<CompletableFuture<Void>>();
        var interruptedAfterWrite = new AtomicBoolean();
        Thread thread = Thread.ofVirtual().start(() -> {
            outcome.set(fallback.writeEventLogDataAsync(items));
            interruptedAfterWrite.set(Thread.currentThread().isInterrupted());
        });
        return new WriterThread(thread, outcome, interruptedAfterWrite);
    }

    public boolean isInTimedWait() {
        return thread.getState() == Thread.State.TIMED_WAITING;
    }

    public void interrupt() {
        thread.interrupt();
    }

    /**
     * Ждёт конца записи и требует её исход: запись, бросившая синхронно, оставила бы флаг прерывания
     * невыставленным, и проверка флага прошла бы впустую.
     */
    public void awaitFinished(String message) throws InterruptedException {
        thread.join(10_000);
        assertFalse(thread.isAlive(), message);
        assertNotNull(outcome.get(), "запись вернула исход, а не бросила");
    }

    public CompletableFuture<Void> outcome() {
        return outcome.get();
    }

    public boolean interruptedAfterWrite() {
        return interruptedAfterWrite.get();
    }
}
