package com.onec.log.manager;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Часы, которые двигает только тест: паузу повторной попытки до {@code max-restart-delay-sec}
 * иначе пришлось бы проверять реальным сном.
 *
 * <p>Считает свои чтения: спящий цикл экспортёра сверяется с часами каждые 200 мс, и рост счётчика —
 * единственный признак того, что цикл уже спит, который тест может наблюдать, не угадывая время.
 */
final class ManualClock implements InstantSource {

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    private final AtomicLong reads = new AtomicLong();

    @Override
    public Instant instant() {
        reads.incrementAndGet();
        return now.get();
    }

    void advance(Duration by) {
        now.updateAndGet(current -> current.plus(by));
    }

    long reads() {
        return reads.get();
    }
}
