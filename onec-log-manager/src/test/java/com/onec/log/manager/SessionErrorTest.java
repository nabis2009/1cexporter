package com.onec.log.manager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.NoOpEventLogWriter;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Error} на потоке экспортёра в менеджере — отказ экспортёра, а не молчаливый выход цикла
 * (#134, ADR-0013).
 *
 * <p>До #134 {@code Error} проходил все три уровня: сессия ловила {@code Exception}, цикл —
 * {@code RuntimeException}, задача — {@code Exception}. Цикл выходил без строки в журнале, отказ не
 * записывался, экспортёр поднимал только ревайвал — без паузы и без причины на экране. Каждый тест
 * краснеет на develop: отказа нет, а у задачи нет и строки.
 *
 * <p>Время двигает тест ({@link ManualClock}), как в {@link ExporterRetryPauseTest}.
 */
class SessionErrorTest {

    private static final String LINKAGE = "Could not initialize class com.example.Codec";

    @TempDir
    Path tempDir;

    private final Configuration configuration = new Configuration();
    private final ManualClock clock = new ManualClock();

    @BeforeEach
    void setUp() {
        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.emptyList());
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");
        configuration.setRestartDelaySec(1);
    }

    /**
     * {@code Error} из сессии — здесь из чтения курсора, на потоке сессии, — отказ, как исключение
     * сессии: причина на экране, цикл жив и повторяет сессию после паузы.
     */
    @Test
    void errorFromTheSession_isAFailure_andTheLoopRetriesAfterThePause() throws IOException {
        String infoBase = infoBase("ib");
        String key = key(infoBase);
        AtomicInteger sessions = new AtomicInteger();

        try (ExportersManager manager = startedManager(_ -> {
            sessions.incrementAndGet();
            return new CursorReadError();
        })) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(key)),
                    "Error сессии — отказ экспортёра");
            assertEquals("NoClassDefFoundError: " + LINKAGE, manager.getExporterFailures().get(key).reason());
            assertTrue(manager.getActiveExporters().contains(key), "цикл не выходит");

            awaitLoopAsleep();
            clock.advance(Duration.ofSeconds(1));
            assertTrue(awaitCondition(() -> sessions.get() == 2), "после паузы цикл повторяет сессию");
            assertTrue(awaitCondition(() -> {
                ExporterFailure failure = manager.getExporterFailures().get(key);
                return failure != null && failure.consecutiveFailures() == 2;
            }), "серия продолжается");
        }
    }

    /**
     * {@code Error} в цикле вне сессии записывается как отказ задачи — пока ключ ещё принадлежит
     * циклу. Ловить его в задаче поздно: после {@code releaseOwnership} отказ не записался бы.
     */
    @Test
    void errorInTheLoopOutsideTheSession_isATaskFailure() throws IOException {
        String infoBase = infoBase("ib");
        String key = key(infoBase);

        try (ExportersManager manager = startedManager(_ -> new NoOpEventLogWriter())) {
            manager.setBeforeSessionHook(() -> {
                throw new NoClassDefFoundError("hook");
            });
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(key)),
                    "Error цикла — отказ экспортёра");
            assertEquals("NoClassDefFoundError: hook", manager.getExporterFailures().get(key).reason());
            assertTrue(awaitCondition(() -> !manager.getActiveExporters().contains(key)), "цикл вышел");
        }
    }

    /**
     * {@code Error} после того, как цикл отпустил ключ, ловит уже задача. Записать отказ некуда — ключ
     * больше не цикла, — но строка ERROR со стектрейсом остаётся. Не пойманный, он ушёл бы в
     * {@code Future} задачи, который никто не читает.
     */
    @Test
    void errorAfterTheLoopReleasedTheKey_isLoggedByTheTask() throws IOException {
        String infoBase = infoBase("ib");
        String key = key(infoBase);

        try (LogCapture log = new LogCapture();
             ExportersManager manager = startedManager(_ -> new NoOpEventLogWriter())) {
            manager.setBeforeSessionHook(() -> {
                throw new NoClassDefFoundError("hook");
            });
            manager.setAfterOwnershipReleasedHook(() -> {
                throw new NoClassDefFoundError("released");
            });
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            assertTrue(awaitCondition(() -> log.events().stream().anyMatch(e -> isTaskLine(e, key))),
                    "Error задачи — строка ERROR со стектрейсом: " + log.events());
        }
    }

    /**
     * {@code Error} в конструкторе экспортёра закрывает хранилище, которым ещё никто не владеет, — как
     * исключение. Иначе хранилище утекало бы со всеми своими потоками на каждой попытке.
     */
    @Test
    void errorInTheExporterConstructor_closesTheStorage() throws IOException {
        String infoBase = infoBase("ib");
        String key = key(infoBase);
        var issued = new CopyOnWriteArrayList<CountingWriter>();

        try (ExportersManager manager = new ExportersManager(configuration, _ -> {
            var writer = new CountingWriter();
            issued.add(writer);
            return writer;
        })) {
            manager.setClock(clock);
            manager.setExportMetrics(new ExportMetrics(new SimpleMeterRegistry()) {
                @Override
                public void initializeForExporter(String destination, String exporterName,
                                                  @Nullable String storageQualifier) {
                    throw new NoClassDefFoundError("metrics");
                }
            });
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(key)));
            assertEquals("NoClassDefFoundError: metrics", manager.getExporterFailures().get(key).reason());
        }
        assertFalse(issued.isEmpty());
        assertEquals(1, issued.getFirst().closeCount.get(), "хранилище закрыто ровно один раз");
    }

    // --- helpers -------------------------------------------------------------------------------------

    private ExportersManager startedManager(StorageFactory factory) {
        ExportersManager manager = new ExportersManager(configuration, factory);
        manager.setClock(clock);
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

    private static String key(String path) {
        return new ExporterKey(path, "S1").toKey();
    }

    /** Как {@link ExporterRetryPauseTest}: три новых чтения часов — цикл прочёл начало сна. */
    private void awaitLoopAsleep() {
        long before = clock.reads();
        assertTrue(awaitCondition(() -> clock.reads() >= before + 3), "цикл обязан заснуть");
    }

    /** Строка задачи об обрыве, со стектрейсом {@code Error} из крючка. */
    private static boolean isTaskLine(ILoggingEvent event, String key) {
        return event.getLevel() == Level.ERROR
                && event.getFormattedMessage().startsWith("Exporter task for " + key + " terminated unexpectedly")
                && event.getThrowableProxy() != null
                && "released".equals(event.getThrowableProxy().getMessage());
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

    /** Хранилище, у которого чтение курсора бросает {@code Error} — на потоке сессии, синхронно. */
    private static final class CursorReadError implements EventLogWriter, EventLogPositionReader {
        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
            throw new NoClassDefFoundError(LINKAGE);
        }

        @Override
        public void close() {
            // nothing to release
        }
    }

    /** Writer, который только считает закрытия. */
    private static final class CountingWriter implements EventLogWriter {
        private final AtomicInteger closeCount = new AtomicInteger();

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
            closeCount.incrementAndGet();
        }
    }
}
