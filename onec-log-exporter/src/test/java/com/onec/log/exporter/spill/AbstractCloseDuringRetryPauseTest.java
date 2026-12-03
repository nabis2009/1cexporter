package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AbstractStorageSettings;
import com.onec.log.exporter.connection.ConnectionManager;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static com.onec.log.exporter.spill.SpillTestSupport.assertSpilled;
import static com.onec.log.exporter.spill.SpillTestSupport.withSpill;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab #123: закрытие хранилища посреди асинхронной паузы повтора записи не должно вешать запись.
 *
 * <p>Отправка не удаётся, и запись идёт на повтор, перед которым выжидает паузу. Прежде пауза шла через
 * {@code delayedExecutor} на исполнителе хранилища, а {@code close()} хранилища этот исполнитель закрывает:
 * отложенную задачу закрытый исполнитель отвергал, и будущее паузы не завершалось никогда. Поток записи стоял в
 * {@code join()} до конца процесса, батч не попадал ни в хранилище, ни в спилл, ни в {@code events.lost}. На
 * прежнем коде все случаи красные по времени: запись не завершается.
 *
 * <p>Пауза в тестах нарочно дольше дренажа закрытия (2 с), см. {@link #retryOnceAfterLongPause}. Запись, которая
 * после закрытия досыпает паузу, а не кончается сразу, отдаёт батч уже закрытому спиллу — тоже
 * {@code events.lost}.
 *
 * <p>Второй тест — боевой путь: хранилище закрывается посреди записи только после форсированной остановки
 * экспортёра, которая уже прервала поток записи. {@code join()} прерывание не обрывает, так что запись ждёт паузу
 * дальше, и после закрытия батч ложится в спилл на прерванном потоке (#124).
 *
 * <p>Наследник даёт бэкенд, у которого каждая отправка не удаётся, и ожидание того, что запись уснула в паузе.
 */
public abstract class AbstractCloseDuringRetryPauseTest {

    private static final String DESTINATION = "storage";
    private static final int ITEMS = 4;
    private static final Set<String> PAUSE_METHODS = Set.of("pause", "waitOutPause");

    @TempDir
    protected Path tempDir;

    /** Хранилище, у которого каждая отправка не удаётся; повтор настроен {@link #retryOnceAfterLongPause}. */
    protected abstract EventLogWriter storage(ExportMetrics metrics);

    /**
     * Ждёт, пока запись уснёт в паузе перед повтором: первая отправка не удалась, и запись, если путь повтора
     * этого требует, сбросила клиента — подключается уже следующая попытка (#122). Дальше в цепочке только пауза.
     */
    protected abstract void awaitRetryPause() throws InterruptedException;

    /** Сколько отправок дошло до бэкенда. */
    protected abstract int sendAttempts();

    @Test
    @Timeout(90)
    @DisplayName("Закрытие посреди паузы повтора: запись сразу кончается «closed», батч в спилле, а не в events.lost")
    void closeDuringRetryPauseSpillsBatch() throws Exception {
        var registry = new SimpleMeterRegistry();
        var fallback = fallback(registry);
        var writer = writeIntoRetryPause(fallback);

        assertTimeoutPreemptively(Duration.ofSeconds(10), fallback::close);
        writer.awaitFinished("запись, застигнутая закрытием в паузе, завершилась");

        assertFalse(writer.interruptedAfterWrite(), "закрытие будит паузу, не прерывая поток записи");
        assertSpilledAsClosedInPause(registry, writer);
    }

    @Test
    @Timeout(90)
    @DisplayName("Закрытие посреди паузы повтора прерванной записи: батч в спилле, флаг прерывания остаётся")
    void closeDuringRetryPauseOfInterruptedWriteSpillsBatch() throws Exception {
        var registry = new SimpleMeterRegistry();
        var fallback = fallback(registry);
        var writer = writeIntoRetryPause(fallback);

        // Так форсированная остановка экспортёра застаёт поток записи: join() прерывание не обрывает.
        writer.interrupt();
        assertTimeoutPreemptively(Duration.ofSeconds(10), fallback::close);
        writer.awaitFinished("прерванная запись, застигнутая закрытием в паузе, завершилась");

        assertTrue(writer.interruptedAfterWrite(), "флаг прерывания возвращается вызывающему");
        assertSpilledAsClosedInPause(registry, writer);
    }

    /** Одна повторная отправка, пауза перед ней 5–10 с — дольше дренажа закрытия. */
    protected static <S extends AbstractStorageSettings> S retryOnceAfterLongPause(S settings) {
        settings.setMaximumRetries(1);
        settings.setRetryBaseDelayMs(10_000L);
        settings.setMaxRetryTimeout(Duration.ofSeconds(30));
        return settings;
    }

    private FallbackEventLogWriter fallback(SimpleMeterRegistry registry) {
        var metrics = new ExportMetrics(registry);
        return withSpill(storage(metrics), metrics, tempDir.resolve("spill"), DESTINATION);
    }

    private WriterThread writeIntoRetryPause(FallbackEventLogWriter fallback) throws InterruptedException {
        var writer = WriterThread.start(fallback, sameDateTimeBatch());
        awaitRetryPause();
        return writer;
    }

    private void assertSpilledAsClosedInPause(SimpleMeterRegistry registry, WriterThread writer) {
        assertEquals(1, sendAttempts(), "повторной отправки нет: закрытие застало паузу перед ней");
        Throwable closed = assertSpilled(registry, writer, ITEMS);
        assertEquals("Storage is closed", closed.getMessage(), "запись кончилась исключением закрытия");
        assertTrue(thrownByPause(closed), () -> "закрытие застало паузу, а не подключение после неё: "
                + Arrays.toString(closed.getStackTrace()));
    }

    /**
     * Родилось ли исключение закрытия в паузе: в её ожидании на собственном потоке ({@code waitOutPause}) или в
     * самом {@link ConnectionManager#pause}, если менеджер к её началу уже закрыт. Закрытие, промахнувшееся мимо
     * паузы — до #122 в переподключение перед ней, теперь в подключение следующей попытки после неё, — кончает
     * запись тем же «closed» и тем же спиллом, причём и на коде до #123: без этой проверки тест остался бы
     * зелёным, не проверив паузу.
     *
     * <p>Методы сверяются по имени целиком: имя лямбды внутри {@code pause} выбирает компилятор.
     */
    private static boolean thrownByPause(Throwable closed) {
        return Arrays.stream(closed.getStackTrace()).anyMatch(frame ->
                frame.getClassName().equals(ConnectionManager.class.getName())
                        && PAUSE_METHODS.contains(frame.getMethodName()));
    }

    /** Батч с одной датой: ES/OS кладут его в один индекс, то есть в один bulk-запрос. */
    private static List<EventLogItem> sameDateTimeBatch() {
        LocalDateTime when = LocalDateTime.of(2026, 10, 2, 12, 0);
        List<EventLogItem> batch = new ArrayList<>(ITEMS);
        for (int i = 1; i <= ITEMS; i++) {
            batch.add(TestDataGenerator.builder()
                    .id(i).fileName("00000001.lgp").endPosition(i).lgfEndPosition(i).dateTime(when).build());
        }
        return batch;
    }
}
