package com.onec.log.exporter.spill;

import ch.qos.logback.classic.Level;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * {@code Error} в replay файла спилла (#137, ADR-0014) — не неудача файла: не засчитывается, в карантин
 * не ведёт, файл уходит в конец очереди.
 *
 * <p>Хранилище здесь принимает всё, кроме «отравленного» батча, которого узнаёт по размеру. Свежие
 * записи имитирует {@link SpillReplayService#recordAcceptance()} перед каждым проходом: в такой
 * обстановке обычная неудача засчитывается, и порог карантина 1 отправил бы файл в карантин на первой
 * же засчитанной.
 */
@DisplayName("Error в replay файла спилла")
class SpillReplayErrorTest {

    private static final int POISON_SIZE = 7;
    private static final int GOOD_SIZE = 3;
    private static final String EXPORTER = "db1";
    private static final String QUALIFIER = "q1";

    @TempDir
    Path tempDir;

    private DiskSpillWriter spillWriter;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;
    private final PoisonedStorage storage = new PoisonedStorage();

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
        spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, "test", metrics);
    }

    @AfterEach
    void tearDown() {
        spillWriter.close();
    }

    private SpillReplayService service(DiskSpillWriter writer) {
        // Час между тиками: расписание за тест не сработает, проходы запускает сам тест.
        return new SpillReplayService(writer, storage, () -> CircuitBreaker.State.CLOSED, "test", metrics, null,
                new SpillReplayService.Settings(3600, 72, true, 1, EXPORTER, QUALIFIER));
    }

    /** Проход, перед которым хранилище приняло свежую запись. */
    private static void tickWithFreshWrite(SpillReplayService service) {
        service.recordAcceptance();
        service.replayPending();
    }

    private double replayFailures() {
        Counter counter = registry.find("onec.log.spill.replay.failures").tag("exporter", EXPORTER).counter();
        return counter == null ? 0 : counter.count();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Poison.class, names = {"THROWN", "FAILED_FUTURE"})
    @DisplayName("Error не засчитывается и в карантин не ведёт, хотя хранилище принимает другое")
    void anErrorIsNotCountedAndNeverQuarantines(Poison poison) throws Exception {
        storage.poison = poison;
        spillWriter.write(TestDataGenerator.generateBatch(POISON_SIZE));

        try (SpillReplayService service = service(spillWriter)) {
            for (int pass = 0; pass < 4; pass++) {
                tickWithFreshWrite(service);
            }
        }

        assertEquals(List.of(POISON_SIZE, POISON_SIZE, POISON_SIZE, POISON_SIZE), storage.attempts,
                "каждый проход пробовал файл");
        assertEquals(1, spillWriter.getPendingFileCount(), "файл в буфере");
        assertEquals(0, spillWriter.getQuarantineFileCount(), "в карантин не ушёл");
        assertEquals(4.0, replayFailures(), "неудачный replay виден в счётчике");
    }

    @Test
    @DisplayName("файл с Error уходит в конец очереди и не держит остальные")
    void anErrorSendsTheFileToTheBackOfTheQueue() throws Exception {
        storage.poison = Poison.THROWN;
        spillWriter.write(TestDataGenerator.generateBatch(POISON_SIZE));
        spillWriter.write(TestDataGenerator.generateBatch(GOOD_SIZE));

        try (SpillReplayService service = service(spillWriter)) {
            service.replayPending();
            assertEquals(List.of(POISON_SIZE), storage.attempts, "предпосылка: первым шёл отравленный, проход встал");

            service.replayPending();
        }

        assertEquals(List.of(POISON_SIZE, GOOD_SIZE, POISON_SIZE), storage.attempts,
                "второй проход начал с другого файла");
        assertEquals(1, spillWriter.getPendingFileCount(), "в буфере остался только отравленный");
    }

    @Test
    @DisplayName("Error при чтении файла тоже не засчитывается")
    void anErrorReadingTheFileIsNotCountedEither() throws Exception {
        Path poisoned = tempDir.resolve("spill-1-1.jsonl");
        Path good = tempDir.resolve("spill-1-2.jsonl");
        DiskSpillWriter writer = mock(DiskSpillWriter.class);
        when(writer.listSpillFiles()).thenReturn(List.of(poisoned, good));
        when(writer.read(poisoned)).thenThrow(new StackOverflowError());
        when(writer.read(good)).thenReturn(TestDataGenerator.generateBatch(GOOD_SIZE));
        when(writer.cleanup(anyLong(), anyBoolean(), anyBoolean())).thenReturn(DiskSpillWriter.CleanupResult.NONE);

        try (SpillReplayService service = service(writer)) {
            tickWithFreshWrite(service);
            tickWithFreshWrite(service);
        }

        verify(writer).delete(good);
        verify(writer, never()).delete(poisoned);
        verify(writer, never()).quarantine(any(), anyBoolean());
        assertEquals(2.0, replayFailures());
    }

    /**
     * Хранилище, завернувшее {@code Error} в своё исключение, сообщает свой сбой — это обычная неудача,
     * и она засчитывается (#129). Закреплено, что ADR-0014 этого не меняет: зелёный и без него.
     */
    @Test
    @DisplayName("Error, завёрнутый хранилищем, — обычная неудача (#129)")
    void anErrorWrappedByTheStorageIsAnOrdinaryFailure() throws Exception {
        storage.poison = Poison.WRAPPED_BY_STORAGE;
        spillWriter.write(TestDataGenerator.generateBatch(POISON_SIZE));

        try (SpillReplayService service = service(spillWriter)) {
            service.replayPending();       // первый взгляд: засчитывать не с чем
            tickWithFreshWrite(service);   // хранилище приняло другое — неудача засчитана
        }

        assertEquals(1, spillWriter.getQuarantineFileCount(), "порог 1 — файл в карантине");
        assertEquals(0, spillWriter.getPendingFileCount());
    }

    @Test
    @DisplayName("повтор Error — одна строка WARN, после проигранного файла — снова ERROR")
    void aRepeatedErrorIsOneLineUntilAFileIsReplayed() throws Exception {
        storage.poison = Poison.THROWN;
        spillWriter.write(TestDataGenerator.generateBatch(POISON_SIZE));

        try (CapturedLog log = CapturedLog.of(SpillReplayService.class);
             SpillReplayService service = service(spillWriter)) {
            service.replayPending();
            service.replayPending();
            spillWriter.write(TestDataGenerator.generateBatch(GOOD_SIZE));
            service.replayPending();   // отравленный ждёт дольше нового и снова впереди
            service.replayPending();   // теперь новый впереди: проигран, затем отравленный

            assertEquals(List.of(POISON_SIZE, POISON_SIZE, POISON_SIZE, GOOD_SIZE, POISON_SIZE), storage.attempts,
                    "предпосылка: порядок проходов");
            List<String> lines = log.events().stream()
                    .filter(e -> e.getFormattedMessage().contains("could not be replayed"))
                    .map(e -> e.getLevel() + (e.getThrowableProxy() != null ? " со стектрейсом" : ""))
                    .toList();
            assertEquals(List.of("ERROR со стектрейсом", "WARN", "WARN", "ERROR со стектрейсом"), lines);
            assertTrue(log.events(Level.ERROR).getFirst().getFormattedMessage().contains("ADR-0014"));
        }
    }

    /** Как отравленный батч сообщает {@code Error}. */
    enum Poison {
        /** Бросает сам вызов записи — так у Logstash. */
        THROWN,
        /** Причина failed future — так у HTTP-хранилищ. */
        FAILED_FUTURE,
        /** Хранилище завернуло его в своё исключение (#129). */
        WRAPPED_BY_STORAGE
    }

    /** Принимает всё, кроме батча размером {@link #POISON_SIZE}: на нём — {@code Error}, как велит тест. */
    private static final class PoisonedStorage implements EventLogWriter {
        final List<Integer> attempts = new CopyOnWriteArrayList<>();
        volatile Poison poison = Poison.THROWN;

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> items) {
            attempts.add(items.size());
            if (items.size() != POISON_SIZE) {
                return CompletableFuture.completedFuture(null);
            }
            Error error = new NoClassDefFoundError("Could not initialize class com.example.Codec");
            return switch (poison) {
                case THROWN -> throw error;
                case FAILED_FUTURE -> CompletableFuture.failedFuture(error);
                case WRAPPED_BY_STORAGE -> CompletableFuture.failedFuture(
                        new StorageException("Bulk request failed", error));
            };
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}
