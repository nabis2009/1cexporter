package com.onec.log.exporter.spill;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Регрессионные тесты #143: сбой после того, как хранилище приняло батч в replay
 * (удаление файла, подтверждение водяного знака, метрики), не засчитывается файлу,
 * не ведёт в карантин и не вызывает повторной доставки того же батча.
 */
@DisplayName("Сбой после принятой записи в replay (#143)")
class SpillReplayPostDeliveryFailureTest {

    private static final String DESTINATION = "clickhouse";

    @TempDir
    Path tempDir;

    private Path spillDir;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;
    private EventLogWriter primaryWriter;

    @BeforeEach
    void setUp() {
        spillDir = tempDir.resolve("spill");
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
        primaryWriter = mock(EventLogWriter.class);
        when(primaryWriter.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    @DisplayName("сбой удаления после доставки: нет дублей, курсор подтверждён, нет карантина и ложных потерь")
    void deleteFailureAfterDeliveryDoesNotReplayAgainOrQuarantine() throws Exception {
        try (CapturedLog log = CapturedLog.of(SpillReplayService.class);
             DiskSpillWriter realWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             DiskSpillWriter writer = spy(realWriter);
             SpillReplayService service = new SpillReplayService(writer, primaryWriter,
                     () -> CircuitBreaker.State.CLOSED, DESTINATION, metrics, null,
                     new SpillReplayService.Settings(3600, 72, true, 2, "db1", "q1"))) {

            List<Integer> confirmedLost = new ArrayList<>();
            AtomicInteger chargedLoss = new AtomicInteger();
            SpillWatermarkCoordinator coordinator = new SpillWatermarkCoordinator(
                    (seq, pos, lost) -> confirmedLost.add(lost), chargedLoss::addAndGet);
            service.setSpillWatermarkCoordinator(coordinator);

            Path firstFile = writer.write(TestDataGenerator.generateBatch(4));
            coordinator.register(firstFile, 0, new EventLogPosition("a.lgp", 100, 0, 0), 4);

            AtomicInteger deleteAttemptsForFirst = new AtomicInteger();
            doAnswer(inv -> {
                Path target = inv.getArgument(0);
                if (target.equals(firstFile) && deleteAttemptsForFirst.incrementAndGet() <= 2) {
                    throw new IOException("file locked by antivirus");
                }
                return inv.callRealMethod();
            }).when(writer).delete(any());

            service.replayPending();

            assertEquals(List.of(0), confirmedLost, "курсор подтверждён сразу после доставки");
            assertEquals(1, deleteAttemptsForFirst.get());
            assertTrue(Files.exists(firstFile), "файл ещё на диске после неудачного удаления");
            verify(primaryWriter, times(1)).writeEventLogDataAsync(anyList());

            service.recordAcceptance();
            service.recordAcceptance();
            Path secondFile = writer.write(TestDataGenerator.generateBatch(3));
            coordinator.register(secondFile, 1, new EventLogPosition("a.lgp", 200, 0, 0), 3);

            service.replayPending();

            assertEquals(List.of(0, 0), confirmedLost, "второй файл проигран, первый не заблокировал проход");
            assertEquals(2, deleteAttemptsForFirst.get());
            verify(primaryWriter, times(2)).writeEventLogDataAsync(anyList());
            assertFalse(Files.exists(secondFile), "второй файл удалён");
            assertTrue(Files.exists(firstFile), "первый файл всё ещё ждёт удаления");

            service.replayPending();

            assertEquals(3, deleteAttemptsForFirst.get());
            assertFalse(Files.exists(firstFile), "на третьем проходе первый файл удалён");
            verify(primaryWriter, times(2)).writeEventLogDataAsync(anyList());
            verify(writer, never()).quarantine(any(), any(Boolean.class));
            assertEquals(0, chargedLoss.get(), "ложных потерь нет");
            assertEquals(0L, counter("onec.log.spill.replay.failures"), "сбой удаления не считается провалом replay");
            assertEquals(0L, counter("onec.log.events.spill.quarantined"), "доставленный файл не уходит в карантин");
            assertEquals(7L, counter("onec.log.events.spill.replayed"), "оба батча учтены как проигранные по одному разу");

            List<ILoggingEvent> deleteErrors = log.events(Level.ERROR).stream()
                    .filter(e -> e.getFormattedMessage().contains("Could not delete already replayed spill file"))
                    .toList();
            assertEquals(1, deleteErrors.size(), "первый сбой удаления — одна строка ERROR: " + deleteErrors);
            assertNotNull(deleteErrors.getFirst().getThrowableProxy(), "первый ERROR со стектрейсом");
            assertTrue(log.events(Level.WARN).stream()
                            .anyMatch(e -> e.getFormattedMessage().contains("Could not delete already replayed spill file")
                                    && e.getFormattedMessage().contains("again")),
                    "повтор той же причины удаления — WARN");
        }
    }

    @Test
    @DisplayName("сбой coordinator.onReplayed после удаления не засчитывается как отказ файла")
    void coordinatorFailureAfterDeleteDoesNotCountAsReplayFailure() throws Exception {
        try (DiskSpillWriter writer = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             SpillReplayService service = new SpillReplayService(writer, primaryWriter,
                     () -> CircuitBreaker.State.CLOSED, DESTINATION, metrics, null,
                     new SpillReplayService.Settings(3600, 72, true, 1, "db1", "q1"))) {

            AtomicBoolean firstConfirm = new AtomicBoolean(true);
            SpillWatermarkCoordinator coordinator = new SpillWatermarkCoordinator(
                    (seq, pos, lost) -> {
                        if (firstConfirm.compareAndSet(true, false)) {
                            throw new IllegalStateException("persister exploded");
                        }
                    },
                    _ -> {});
            service.setSpillWatermarkCoordinator(coordinator);

            Path first = writer.write(TestDataGenerator.generateBatch(2));
            Path second = writer.write(TestDataGenerator.generateBatch(2));
            coordinator.register(first, 0, new EventLogPosition("a.lgp", 10, 0, 0), 2);
            coordinator.register(second, 1, new EventLogPosition("a.lgp", 20, 0, 0), 2);

            service.replayPending();

            verify(primaryWriter, times(2)).writeEventLogDataAsync(anyList());
            assertEquals(0, writer.getPendingFileCount(), "оба файла доставлены и удалены");
            assertEquals(0L, counter("onec.log.spill.replay.failures"), "сбой координатора — не провал replay");
            assertEquals(0L, counter("onec.log.events.spill.quarantined"), "карантина нет");
        }
    }

    @Test
    @DisplayName("сбой метрик после доставки не засчитывается как отказ файла и не обрывает проход")
    void metricsFailureAfterDeliveryDoesNotCountAsReplayFailure() throws Exception {
        ExportMetrics brokenMetrics = mock(ExportMetrics.class);
        doThrow(new RuntimeException("meter registry broken"))
                .when(brokenMetrics).recordSpillReplayed(any(), any(Integer.class));

        try (DiskSpillWriter writer = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
             SpillReplayService service = new SpillReplayService(writer, primaryWriter,
                     () -> CircuitBreaker.State.CLOSED, DESTINATION, brokenMetrics, null,
                     new SpillReplayService.Settings(3600, 72, true, 1, "db1", "q1"))) {

            writer.write(TestDataGenerator.generateBatch(2));
            writer.write(TestDataGenerator.generateBatch(3));

            service.replayPending();

            verify(primaryWriter, times(2)).writeEventLogDataAsync(anyList());
            assertEquals(0, writer.getPendingFileCount(), "проход не оборвался на сбое метрик");
            verify(brokenMetrics, never()).recordSpillReplayFailure(any(), any(), any());
            verify(brokenMetrics, never()).recordSpillQuarantined(any(), any(), any(), any(Integer.class));
        }
    }

    @Test
    @DisplayName("сбой удаления пустого spill-файла не ведёт в карантин и повторяется на следующем проходе")
    void deleteFailureForEmptyFileRetriesWithoutQuarantine() throws Exception {
        DiskSpillWriter writer = mock(DiskSpillWriter.class);
        Path emptyFile = spillDir.resolve("spill-1-0.jsonl");
        when(writer.listSpillFiles()).thenReturn(List.of(emptyFile));
        when(writer.read(emptyFile)).thenReturn(List.<EventLogItem>of());
        when(writer.cleanup(anyLong(), anyBoolean(), anyBoolean())).thenReturn(DiskSpillWriter.CleanupResult.NONE);
        doThrow(new IOException("busy"))
                .doNothing()
                .when(writer).delete(emptyFile);

        try (SpillReplayService service = new SpillReplayService(writer, primaryWriter,
                () -> CircuitBreaker.State.CLOSED, DESTINATION, metrics, null,
                new SpillReplayService.Settings(3600, 72, true, 1, "db1", "q1"))) {
            service.replayPending();
            service.replayPending();

            verify(primaryWriter, never()).writeEventLogDataAsync(anyList());
            verify(writer, times(1)).read(emptyFile);
            verify(writer, times(2)).delete(emptyFile);
            verify(writer, never()).quarantine(any(), any(Boolean.class));
            assertEquals(0L, counter("onec.log.spill.replay.failures"));
        }
    }

    private long counter(String name) {
        return Math.round(registry.find(name).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum());
    }
}
