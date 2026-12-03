package com.onec.log.exporter.spill;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.MDC;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.onec.log.exporter.spill.BreakingDirectoryOpener.listing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * Проход replay, у которого сломался шаг (#137, ADR-0014).
 *
 * <p>Проход идёт по расписанию на виртуальном потоке, чей {@code Future} никто не читает. Поэтому
 * проходы здесь запускаются так же ({@link #passAsScheduled}): то, что вылетело из прохода, тест не
 * видит, как не видел никто в проде, и судит только по следующему проходу.
 */
@DisplayName("Сбой шага прохода replay")
class SpillReplayPassFailureTest {

    @TempDir
    Path tempDir;

    private Path spillDir;
    private final BreakingDirectoryOpener opener = new BreakingDirectoryOpener();
    private ExportMetrics metrics;
    private EventLogWriter primaryWriter;

    @BeforeEach
    void setUp() {
        spillDir = tempDir.resolve("spill");
        metrics = new ExportMetrics(new SimpleMeterRegistry());
        primaryWriter = mock(EventLogWriter.class);
        when(primaryWriter.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));
    }

    /** Один проход так, как его запускает расписание: на своём потоке, чей сбой никто не читает. */
    private static void passAsScheduled(SpillReplayService service) throws InterruptedException {
        Thread.ofVirtual().start(() -> {
            try {
                service.replayPending();
            } catch (Throwable _) {
                // как FutureTask: исключение остаётся в Future, который никто не читает
            }
        }).join();
    }

    private static SpillReplayService service(DiskSpillWriter writer, EventLogWriter primary, ExportMetrics metrics) {
        // Час между тиками: расписание за тест не сработает, проходы запускает сам тест.
        return new SpillReplayService(writer, primary, () -> CircuitBreaker.State.CLOSED, 3600, "test", metrics);
    }

    @Test
    @DisplayName("листинг, сломанный посреди уборки, не останавливает replay")
    void aListingBrokenInCleanupDoesNotStopReplay() throws Exception {
        try (CapturedLog log = CapturedLog.of(DiskSpillWriter.class);
             DiskSpillWriter writer = new DiskSpillWriter(spillDir, 100, "test", metrics, null, null, opener);
             SpillReplayService service = service(writer, primaryWriter, metrics)) {
            opener.breakListings(listing(spillDir, DiskSpillWriter.TEMP_FILE_GLOB));
            writer.write(TestDataGenerator.generateBatch(3));

            passAsScheduled(service);
            assertTrue(opener.brokenListings() > 0, "предпосылка: в уборке листинг сломался");

            writer.write(TestDataGenerator.generateBatch(4));
            passAsScheduled(service);

            verify(primaryWriter, times(2)).writeEventLogDataAsync(anyList());
            assertEquals(0, writer.getPendingFileCount(), "второй проход проиграл и второй файл");
            assertTrue(log.events(Level.WARN).stream()
                            .anyMatch(e -> e.getFormattedMessage().contains("Failed to sweep orphaned temp files")),
                    "сбой уборки — строка WARN, а не тишина");
        }
    }

    /**
     * Листинг буфера сломан насквозь: проход не может ни перечислить файлы, ни дочитать уборку. Но файл
     * карантина, отпустивший курсор, TTL удалил ещё до сбоя — его потеря обязана дойти до счётчика.
     */
    @Test
    @DisplayName("сломанный листинг буфера не прячет потерю, удалённую TTL карантина")
    void aBrokenBufferListingStillChargesTheReleasedLoss() throws Exception {
        long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2);
        Path released = Files.createDirectories(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY))
                .resolve("spill-" + old + "-1-released.jsonl");
        Files.write(released, Collections.nCopies(5, "{}"));
        AtomicInteger lost = new AtomicInteger();
        SpillWatermarkCoordinator coordinator = new SpillWatermarkCoordinator(
                (seq, position, lostEvents) -> fail("подтверждать нечего"), lost::addAndGet);

        try (DiskSpillWriter writer = new DiskSpillWriter(spillDir, 100, "test", metrics, null, null, opener);
             SpillReplayService service = new SpillReplayService(writer, primaryWriter,
                     () -> CircuitBreaker.State.CLOSED, "test", metrics, null,
                     new SpillReplayService.Settings(3600, 1, true, 3, null, null))) {
            service.setSpillWatermarkCoordinator(coordinator);
            writer.write(TestDataGenerator.generateBatch(2));
            opener.breakListings(listing(spillDir, DiskSpillWriter.SPILL_FILE_GLOB));

            passAsScheduled(service);

            assertTrue(opener.brokenListings() > 0, "предпосылка: листинг буфера сломался");
            assertFalse(Files.exists(released), "предпосылка: TTL карантина файл удалил");
            assertEquals(5, lost.get(), "удаление отпустившего курсор файла — потеря, и она засчитана");
        }
    }

    /** Писатель с пустым буфером, чья уборка бросает. */
    private static DiskSpillWriter emptyBuffer() throws Exception {
        DiskSpillWriter writer = mock(DiskSpillWriter.class);
        when(writer.listSpillFiles()).thenReturn(List.of());
        return writer;
    }

    @Test
    @DisplayName("бросившая уборка не останавливает следующие проходы")
    void aCleanupThatThrowsDoesNotStopTheNextPasses() throws Exception {
        DiskSpillWriter writer = emptyBuffer();
        when(writer.cleanup(anyLong(), anyBoolean(), anyBoolean()))
                .thenThrow(new IllegalStateException("disk on fire"));

        try (SpillReplayService service = service(writer, primaryWriter, metrics)) {
            passAsScheduled(service);
            passAsScheduled(service);
        }

        verify(writer, times(2)).listSpillFiles();
        verify(writer, times(2)).cleanup(anyLong(), anyBoolean(), anyBoolean());
    }

    private static Stream<Throwable> cleanupFailures() {
        return Stream.of(
                new IllegalStateException("disk on fire"),
                new NoClassDefFoundError("Could not initialize class Sweeper")
        );
    }

    /**
     * Вытесненный батч держит курсор, пока сверка не подтвердит его с потерей. Уборка, бросив, не вправе
     * отменить сверку того же прохода — иначе курсор стоит, пока уборка не оживёт (#137, #144).
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cleanupFailures")
    @DisplayName("бросившая уборка (RuntimeException и Error) не отменяет сверку вытеснений, а MDC прохода снят")
    void aCleanupThatThrowsDoesNotSkipTheReconcile(Throwable cleanupFailure) throws Exception {
        DiskSpillWriter writer = emptyBuffer();
        when(writer.cleanup(anyLong(), anyBoolean(), anyBoolean()))
                .thenThrow(cleanupFailure);
        List<Integer> confirmedLost = new ArrayList<>();
        SpillWatermarkCoordinator coordinator = new SpillWatermarkCoordinator(
                (seq, position, lostEvents) -> confirmedLost.add(lostEvents),
                _ -> fail("потеря без подтверждения здесь не ожидается"));
        coordinator.register(spillDir.resolve("spill-1-1.jsonl"), 0, new EventLogPosition("a.lgp", 10, 0, 0), 3);

        try (SpillReplayService service = service(writer, primaryWriter, metrics)) {
            service.setSpillWatermarkCoordinator(coordinator);
            service.replayPending();
        }

        assertEquals(List.of(3), confirmedLost, "вытесненный батч подтверждён с потерей в том же проходе");
        assertNull(MDC.get(MdcContextManager.KEY_PHASE), "MDC прохода снят");
        assertNull(MDC.get(MdcContextManager.KEY_STORAGE_TYPE), "MDC прохода снят");
    }

    @Test
    @DisplayName("Error в уборке не останавливает replay: ERROR со стектрейсом, повтор — WARN")
    void anErrorInCleanupDoesNotStopReplay() throws Exception {
        try (CapturedLog log = CapturedLog.of(SpillReplayService.class);
             DiskSpillWriter writer = new DiskSpillWriter(spillDir, 100, "test", metrics, null, null, opener);
             SpillReplayService service = service(writer, primaryWriter, metrics)) {
            opener.breakListings(listing(spillDir, DiskSpillWriter.TEMP_FILE_GLOB))
                    .throwing(() -> new NoClassDefFoundError("Could not initialize class Sweeper"));
            writer.write(TestDataGenerator.generateBatch(3));

            passAsScheduled(service);
            writer.write(TestDataGenerator.generateBatch(4));
            passAsScheduled(service);

            assertTrue(opener.brokenListings() >= 2, "предпосылка: уборка обоих проходов наткнулась на Error");
            verify(primaryWriter, times(2)).writeEventLogDataAsync(anyList());
            assertEquals(0, writer.getPendingFileCount(), "второй проход проиграл и второй файл");
            List<ILoggingEvent> errors = log.events(Level.ERROR);
            assertEquals(1, errors.size(), "одна строка ERROR: " + errors);
            assertNotNull(errors.getFirst().getThrowableProxy(), "первая — со стектрейсом");
            assertTrue(errors.getFirst().getFormattedMessage().contains("the cleanup step failed"),
                    errors.getFirst().toString());
            assertTrue(log.events(Level.WARN).stream()
                            .anyMatch(e -> e.getFormattedMessage().contains("the cleanup step failed again")),
                    "повтор той же причины — WARN");
        }
    }

    @Test
    @DisplayName("повтор причины — одна строка WARN, после чистого шага и на новой причине — снова ERROR")
    void aRepeatedCauseIsOneLineUntilTheStepRunsClean() throws Exception {
        DiskSpillWriter writer = emptyBuffer();
        when(writer.cleanup(anyLong(), anyBoolean(), anyBoolean()))
                .thenThrow(new IllegalStateException("disk on fire"))
                .thenThrow(new IllegalStateException("disk on fire"))
                .thenReturn(DiskSpillWriter.CleanupResult.NONE)
                .thenThrow(new IllegalStateException("disk on fire"))
                .thenThrow(new IllegalStateException("disk is gone"));

        try (CapturedLog log = CapturedLog.of(SpillReplayService.class);
             SpillReplayService service = service(writer, primaryWriter, metrics)) {
            for (int pass = 0; pass < 5; pass++) {
                service.replayPending();
            }

            List<String> lines = log.events().stream()
                    .filter(e -> e.getFormattedMessage().contains("the cleanup step failed"))
                    .map(e -> e.getLevel() + (e.getThrowableProxy() != null ? " со стектрейсом" : ""))
                    .toList();
            assertEquals(List.of("ERROR со стектрейсом", "WARN", "ERROR со стектрейсом", "ERROR со стектрейсом"),
                    lines);
        }
    }
}
