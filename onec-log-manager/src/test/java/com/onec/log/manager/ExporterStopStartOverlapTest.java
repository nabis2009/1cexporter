package com.onec.log.manager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import com.onec.log.model.EventLogPosition;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Перекрытие старого и нового цикла одного ключа (#117): остановка по ключу поток цикла не
 * прерывает, остановленная сессия доживает, а явный старт тут же поднимает новый цикл того же
 * ключа. По ключу пишет только цикл, который им владеет, — доживающий не трогает ни запись об
 * отказе и серию нового, ни его место среди работающих, ни счётчик ошибок.
 *
 * <p>Старую сессию тест держит в нужной точке сам: в чтении курсора — не завершая его
 * ({@link CursorOnDemandWriter#nextRead()}), после выхода из чтения журнала — задерживая закрытие
 * хранилища ({@link CursorOnDemandWriter#holdClose()}). У каждой сессии своё хранилище, поэтому
 * чтения старой и новой не путаются.
 *
 * <p>Тесты разнесены так, чтобы каждый краснел от снятия проверки владения в своём месте: старая
 * сессия, дочитав курсор, и снимает причину, и потом возвращается без исключения — тест, заставший
 * оба события, не различил бы, какое из них сработало. Исключения два. Первый тест, кроме своего
 * утверждения, проверяет конец сценария #117 целиком, и его конец краснеет и от проверок при
 * возврате сессии и при выходе цикла. Проверка при добавлении в работающие не закреплена ничем:
 * порядок старта задач старого и нового цикла без шва не задать.
 */
class ExporterStopStartOverlapTest {

    @TempDir
    Path tempDir;

    private final Configuration configuration = new Configuration();
    private final ManualClock clock = new ManualClock();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() {
        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.emptyList());
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");
        configuration.setRestartDelaySec(1);
        // Старое чтение курсора завершает тест, а не таймаут.
        configuration.setReadingTimeout(60);
    }

    /**
     * Мутация: без проверки владения в {@code endFailure} старая сессия, дочитав курсор, снимает
     * причину, которую записал новый цикл. Утверждение делается, пока старая сессия держится в
     * закрытии хранилища: до возврата, а значит и до забывания серии.
     */
    @Test
    void oldSessionReachingWork_doesNotClearTheFailureOfTheNewLoop() throws Exception {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        CursorOnDemandWriter old = new CursorOnDemandWriter();
        CursorOnDemandWriter current = new CursorOnDemandWriter();
        old.holdClose();

        try (ExportersManager manager = startedManager(old, current)) {
            try {
                assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
                var oldRead = old.nextRead();
                assertTrue(manager.stopExporterByKey(key));
                assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

                current.nextRead().completeExceptionally(new IllegalStateException("cursor index is unreachable"));
                assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(key)),
                        "новый цикл отказал на чтении курсора");

                oldRead.complete(null);
                old.awaitCloseStarted();

                assertTrue(manager.getExporterFailures().containsKey(key),
                        "старая сессия дошла до работы — но отказ принадлежит новому циклу, и снимать его не ей");
                assertEquals(1, manager.getFailingExportersCount());
            } finally {
                old.releaseClose();
            }

            // Конец сценария #117 целиком: старая сессия дочитала курсор и вышла, а новый цикл —
            // среди работающих, и его отказ на экране.
            assertTrue(staysTrue(() -> manager.getExporterFailures().containsKey(key)
                            && manager.getRunningExporterKeys().contains(key)),
                    "после выхода старой сессии новый цикл работает и его отказ виден");
        }
    }

    /**
     * Мутация: без проверки владения при возврате сессии старая сессия, вернувшаяся без исключения,
     * забывает запись и серию нового цикла. Старая дошла до работы ещё до остановки, поэтому
     * снятие причины здесь не участвует.
     */
    @Test
    void oldSessionReturningNormally_doesNotForgetTheFailureOfTheNewLoop() throws Exception {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        CursorOnDemandWriter old = new CursorOnDemandWriter();
        CursorOnDemandWriter current = new CursorOnDemandWriter();
        old.holdClose();

        try (ExportersManager manager = startedManager(old, current)) {
            try {
                assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
                old.nextRead().complete(null);
                assertTrue(manager.stopExporterByKey(key));
                old.awaitCloseStarted();
                assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

                current.nextRead().completeExceptionally(new IllegalStateException("cursor index is unreachable"));
                assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(key)),
                        "новый цикл отказал на чтении курсора");
            } finally {
                old.releaseClose();
            }

            assertTrue(staysTrue(() -> manager.getExporterFailures().containsKey(key)),
                    "старая сессия вернулась без исключения — но серия принадлежит новому циклу");
        }
    }

    /**
     * Мутация: без проверки владения в {@code finally} цикла выход старого цикла выбивает ключ из
     * работающих, хотя новый цикл того же ключа работает, — {@code /api/status} показывал бы его
     * ожидающим до его собственного выхода.
     */
    @Test
    void oldLoopExiting_keepsTheNewLoopAmongRunning() throws Exception {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        CursorOnDemandWriter old = new CursorOnDemandWriter();
        CursorOnDemandWriter current = new CursorOnDemandWriter();
        old.holdClose();

        try (ExportersManager manager = startedManager(old, current)) {
            try {
                assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
                old.nextRead().complete(null);
                assertTrue(manager.stopExporterByKey(key));
                old.awaitCloseStarted();
                assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
                current.nextRead().complete(null);
                assertTrue(awaitCondition(() -> manager.getRunningExporterKeys().contains(key)));
            } finally {
                old.releaseClose();
            }

            assertTrue(staysTrue(() -> manager.getRunningExporterKeys().contains(key)),
                    "старый цикл вышел — новый того же ключа по-прежнему работает");
            assertEquals(1, manager.getRunningExportersCount());
        }
    }

    /**
     * Мутация: без проверки владения при записи отказа старая сессия, остановленная посреди
     * чтения курсора, отказывает уже после старта нового цикла и вписывает отказ на его ключ.
     * Здоровый экспортёр остался бы «в отказе»: дошедшая до работы сессия причину больше не
     * снимет. Счётчик ошибок не растёт вместе с записью — инвариант «причина видна ⇔ счётчик
     * растёт».
     */
    @Test
    void oldSessionFailingAfterStop_recordsNothingOnTheNewLoop() throws Exception {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        CursorOnDemandWriter old = new CursorOnDemandWriter();
        CursorOnDemandWriter current = new CursorOnDemandWriter();

        try (LogCapture log = new LogCapture();
             ExportersManager manager = startedManager(old, current)) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            var oldRead = old.nextRead();
            assertTrue(manager.stopExporterByKey(key));
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            current.nextRead().complete(null);
            assertTrue(awaitCondition(() -> manager.getRunningExporterKeys().contains(key)));

            oldRead.completeExceptionally(new IllegalStateException("cursor index is unreachable"));
            assertTrue(awaitCondition(() -> stoppedFailureLine(log, key) != null
                            || !manager.getExporterFailures().isEmpty()),
                    "отказ остановленной сессии обязан дойти до менеджера");

            assertEquals(Map.of(), manager.getExporterFailures(),
                    "отказ остановленной сессии — не отказ экспортёра");
            assertEquals(0, manager.getFailingExportersCount());
            assertEquals(0, errorCount(), "и счётчик ошибок экспортёров не растёт");
            assertEquals(List.of(), log.failureEvents(), "ни полной записи, ни строки повтора");
            assertEquals(Level.INFO, Objects.requireNonNull(stoppedFailureLine(log, key)).getLevel());
        }
    }

    /**
     * Мутация: без проверки владения в {@code handleReferenceTimeout} таймауты разрешения ссылок
     * остановленного цикла переходят в счёт нового цикла того же ключа, и тот пропускает событие
     * (сознательная потеря) после меньшего числа собственных таймаутов. Сессией таймаут не вызвать
     * — это отказ конвертера, — поэтому метод вызывается прямо, от имени старого и нового цикла.
     */
    @Test
    void referenceTimeoutsOfAStoppedLoop_doNotCountForTheNewLoop() throws Exception {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        CursorOnDemandWriter old = new CursorOnDemandWriter();
        CursorOnDemandWriter current = new CursorOnDemandWriter();

        try (ExportersManager manager = startedManager(old, current)) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            AtomicBoolean oldLoop = Objects.requireNonNull(manager.loopTokenOf(key));
            old.nextRead().complete(null);
            assertTrue(manager.stopExporterByKey(key));
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            AtomicBoolean newLoop = Objects.requireNonNull(manager.loopTokenOf(key));
            current.nextRead().complete(null);

            manager.handleReferenceTimeout(key, oldLoop, "DB1", timeoutAt(100L));
            manager.handleReferenceTimeout(key, oldLoop, "DB1", timeoutAt(100L));
            manager.handleReferenceTimeout(key, newLoop, "DB1", timeoutAt(100L));
            manager.handleReferenceTimeout(key, newLoop, "DB1", timeoutAt(100L));
            assertFalse(manager.isPoison(key, "f.lgp", 100L),
                    "у нового цикла два собственных таймаута — до предела не дошло");

            manager.handleReferenceTimeout(key, newLoop, "DB1", timeoutAt(100L));
            assertTrue(manager.isPoison(key, "f.lgp", 100L), "третий собственный — позиция отравлена");
        }
    }

    /**
     * Мутация: без проверки владения при регистрации токена сессии цикл, остановленный между
     * проверкой своего токена и запуском сессии, запускает сессию, которую некому отменить: stop
     * уже прошёл, а её токена он не видел.
     */
    @Test
    void loopStoppedBeforeItsSessionStarts_startsNoSession() throws Exception {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        CursorOnDemandWriter writer = new CursorOnDemandWriter();
        AtomicBoolean stopInWindow = new AtomicBoolean();

        try (ExportersManager manager = startedManager(writer)) {
            manager.setBeforeSessionHook(() -> {
                if (stopInWindow.compareAndSet(true, false)) {
                    manager.stopExporterByKey(key);
                }
            });
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            writer.nextRead().completeExceptionally(new IllegalStateException("cursor index is unreachable"));
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(key)));
            awaitLoopAsleep();

            stopInWindow.set(true);
            clock.advance(Duration.ofSeconds(1));

            assertNull(writer.pollRead(Duration.ofSeconds(1)),
                    "цикл остановлен до старта сессии — сессия не начинается");
            assertTrue(awaitCondition(() -> !stopInWindow.get()
                            && !manager.getActiveExporters().contains(key)
                            && !manager.getRunningExporterKeys().contains(key)),
                    "остановка в окне дошла, и цикл вышел");
        }
    }

    /**
     * Мутация: уборка вышедшего цикла, сделанная после того, как он отпустил ключ, снимает имя и
     * токен сессии нового цикла того же ключа, поднятого в это мгновение: сессию нового уже не
     * отменить. Ключ без хранилища — у ключа с хранилищем старт до конца уборки держит привязка,
     * пока имя базы то же.
     *
     * <p>Шов стоит там, где ключ отпущен, — после всей атомарной уборки. Поэтому тест доказывает
     * «после этой точки по ключу ничего не снимается», только пока шов стоит ровно в ней: уборка,
     * вынесенная за шов, его бы не краснила. Сильнее без шва внутри самой операции не сделать.
     */
    @Test
    void loopExitingOnItsOwn_doesNotClearTheStateOfALoopStartedRightAfter() throws Exception {
        String infoBase = infoBase("ib");
        String key = key(infoBase, null);
        CursorOnDemandWriter current = new CursorOnDemandWriter();
        AtomicInteger sessions = new AtomicInteger();
        AtomicBoolean startInWindow = new AtomicBoolean(true);
        AtomicReference<CompletableFuture<EventLogPosition>> currentRead = new AtomicReference<>();
        AtomicBoolean startedInWindow = new AtomicBoolean();

        try (ExportersManager manager = startedManager(_ -> {
            if (sessions.incrementAndGet() == 1) {
                throw new ConfigurationException("Storage not found");
            }
            return current;
        })) {
            manager.setAfterOwnershipReleasedHook(() -> {
                if (!startInWindow.compareAndSet(true, false)) {
                    return;
                }
                // Шов выполняется в потоке цикла: брошенное здесь пропало бы в его задаче, поэтому
                // шов только запоминает, а проверяет поток теста.
                clock.advance(Duration.ofSeconds(2));
                startedInWindow.set(manager.addDirectExporter(infoBase, "DB1"));
                try {
                    currentRead.set(current.pollRead(Duration.ofSeconds(10)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(manager.addDirectExporter(infoBase, "DB1"));
            assertTrue(awaitCondition(() -> currentRead.get() != null),
                    "старый цикл вышел по отказу конфигурации, и шов дождался сессии нового");
            assertTrue(startedInWindow.get(), "ключ свободен — новый цикл стартует в окне");

            assertTrue(staysTrue(() -> manager.getExporterDatabaseNames().containsKey(key)),
                    "имя нового цикла уборка старого не снимает");
            assertTrue(manager.stopExporterByKey(key));
            // Чтение курсора на токен не смотрит — отмена видна, когда сессия из него выйдет.
            Objects.requireNonNull(currentRead.get()).complete(null);
            assertTrue(awaitCondition(() -> !manager.getRunningExporterKeys().contains(key)),
                    "сессия нового цикла отменяется остановкой — её токен уборка старого не сняла");
        }
    }

    // ── Помощники ───────────────────────────────────────────────────────────────────────────────

    /**
     * Менеджер с переданными хранилищами: одно — всем сессиям, несколько — по одному на сессию,
     * в порядке их старта.
     */
    private ExportersManager startedManager(CursorOnDemandWriter... writers) {
        Queue<CursorOnDemandWriter> perSession = new ConcurrentLinkedQueue<>(List.of(writers));
        return startedManager(writers.length == 1
                ? _ -> writers[0]
                : _ -> Objects.requireNonNull(perSession.poll(), "тест не ждал ещё одной сессии"));
    }

    private ExportersManager startedManager(StorageFactory factory) {
        ExportersManager manager = new ExportersManager(configuration, factory);
        manager.setClock(clock);
        manager.setMetrics(new ManagerMetrics(registry, manager));
        manager.start();
        return manager;
    }

    /** Инфобаза прямой регистрации: без {@code 1Cv8.lgf} экспортёр не стартует. */
    private String infoBase(String name) throws IOException {
        Path logFolder = tempDir.resolve(name).resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));
        return tempDir.resolve(name).toString();
    }

    private static String key(String path, @Nullable String storageId) {
        return new ExporterKey(path, storageId).toKey();
    }

    private static ReferenceResolutionTimeoutException timeoutAt(long endPosition) {
        return new ReferenceResolutionTimeoutException("f.lgp", endPosition, new RuntimeException("boom"));
    }

    private double errorCount() {
        Counter counter = registry.find("onec.log.manager.exporters.errors").counter();
        return counter == null ? 0 : counter.count();
    }

    private static ILoggingEvent stoppedFailureLine(LogCapture log, String key) {
        return log.events().stream()
                .filter(e -> e.getFormattedMessage().contains("failed after it was stopped")
                        && e.getFormattedMessage().contains(key))
                .findFirst()
                .orElse(null);
    }

    /** См. {@code ExporterRetryPauseTest#awaitLoopAsleep}: три новых чтения часов — цикл спит. */
    private void awaitLoopAsleep() {
        long before = clock.reads();
        assertTrue(awaitCondition(() -> clock.reads() >= before + 3), "цикл обязан заснуть");
    }

    private static boolean awaitCondition(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        return condition.getAsBoolean();
    }

    /** Условие держится секунду — старый поток за это время успевает дойти до конца. */
    private static boolean staysTrue(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            if (!condition.getAsBoolean()) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        return condition.getAsBoolean();
    }
}
