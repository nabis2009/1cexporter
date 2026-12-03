package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryExhaustedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import com.onec.log.model.EventLogItem;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Обвязка тестов записи через декоратор спилла: декоратор над хранилищем, счётчики и проверка того, что батч
 * записи лёг в спилл.
 */
public final class SpillTestSupport {

    private SpillTestSupport() {
    }

    /** Декоратор спилла с настоящим {@link DiskSpillWriter}; replay не трогает хранилище, батч остаётся на диске. */
    public static FallbackEventLogWriter withSpill(EventLogWriter storage, ExportMetrics metrics, Path spillDir,
                                                   String destination) {
        var spillWriter = new DiskSpillWriter(spillDir, 100, destination, metrics);
        var replayService = new SpillReplayService(spillWriter, storage,
                () -> CircuitBreaker.State.OPEN, 1, destination, metrics);
        return new FallbackEventLogWriter(storage, spillWriter, replayService, metrics, destination);
    }

    public static long counterTotal(SimpleMeterRegistry registry, String name) {
        return (long) registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    /**
     * Пишет батч через декоратор и требует, чтобы запись кончилась спиллом не позже {@code within}: целиком, а
     * не в {@code events.lost}. Запись идёт на потоке, который истечение срока бросает, — хранилище, которое
     * держит поток записи дольше, валит тест по времени, а не вешает его.
     *
     * @return исключение, которым кончилась запись в хранилище
     */
    public static Throwable assertSpilledWithin(Duration within, FallbackEventLogWriter fallback,
                                                SimpleMeterRegistry registry, List<EventLogItem> batch) {
        Throwable outcome = assertTimeoutPreemptively(within,
                () -> fallback.writeEventLogDataAsync(batch).handle((_, failure) -> failure).get(),
                "батч уходит в спилл за попытки записи, а не за цикл подключения");
        Throwable failure = outcome instanceof CompletionException && outcome.getCause() != null
                ? outcome.getCause() : outcome;
        var spilled = assertInstanceOf(SpilledToBufferException.class, failure, "исход записи — спилл");
        assertEquals(batch.size(), counterTotal(registry, "onec.log.events.spilled"), "батч записи лежит в спилле");
        assertEquals(0L, counterTotal(registry, "onec.log.events.lost"), "батч записи не потерян");
        return spilled.getCause();
    }

    /**
     * Пишет батч через декоратор и требует, чтобы батч был потерян, минуя спилл: так кончается запись, которую
     * хранилище провалило {@code Error} (ADR-0007). Декоратор сообщает об этом терминальным отказом записи и сам
     * ничего не считает: в {@code events.lost} батч засчитывает экспортёр, когда курсор уходит за него (ADR-0012).
     *
     * @return исключение, которым кончилась запись в хранилище
     */
    public static Throwable assertLostWithoutSpill(FallbackEventLogWriter fallback, SimpleMeterRegistry registry,
                                                   List<EventLogItem> batch) throws Exception {
        Throwable outcome = fallback.writeEventLogDataAsync(batch).handle((_, failure) -> failure)
                .get(30, TimeUnit.SECONDS);
        Throwable failure = outcome instanceof CompletionException && outcome.getCause() != null
                ? outcome.getCause() : outcome;
        var lost = assertInstanceOf(RetryExhaustedException.class, failure, "исход записи — потеря");
        assertEquals(0L, counterTotal(registry, "onec.log.events.spilled"), "батч записи не лёг в спилл");
        assertEquals(0L, counterTotal(registry, "onec.log.events.lost"),
                "потерю считает экспортёр, а не декоратор");
        return lost.getCause();
    }

    /**
     * Требует, чтобы батч записи целиком лёг в спилл, а не в {@code events.lost}, и исход записи говорил о том же.
     *
     * @return исключение, которым кончилась запись в хранилище
     */
    public static Throwable assertSpilled(SimpleMeterRegistry registry, WriterThread writer, int items) {
        assertEquals(items, counterTotal(registry, "onec.log.events.spilled"), "батч записи лежит в спилле");
        assertEquals(0L, counterTotal(registry, "onec.log.events.lost"), "батч записи не потерян");
        var ex = assertThrows(ExecutionException.class, () -> writer.outcome().get(10, TimeUnit.SECONDS));
        return assertInstanceOf(SpilledToBufferException.class, ex.getCause(), "исход записи — спилл").getCause();
    }
}
