package com.onec.log.exporter.logstash;

import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.WriterThread;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import com.onec.log.testkit.TestPorts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.onec.log.exporter.spill.SpillTestSupport.assertSpilled;
import static com.onec.log.exporter.spill.SpillTestSupport.withSpill;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * GitLab #114: закрытие хранилища посреди повтора отправки не должно стоить батча.
 *
 * <p>Отправка в оборванное соединение падает, и запись идёт на повтор: {@code resetAndBackoff} сбрасывает
 * соединение и выжидает паузу, а подключается уже следующая попытка записи (#122). Запись, которую закрытие
 * застало в паузе, должна отказать сразу: декоратор кладёт её батч в спилл на том же потоке записи, но только
 * пока идёт дренаж его закрытия (2 с).
 *
 * <p>До #122 перед паузой шло переподключение — цикл подключения, и закрытие могло застать его. С #122
 * подключение — одна попытка: к закрытому порту она отказывает сразу, к слушающему — удаётся сразу, и застать
 * её закрытием на localhost нельзя. Обрыв идущей попытки закрытием проверяют {@code ConnectionManagerTest}
 * (фабрика, которая ждёт) и {@code BulkStorageCloseDuringConnectTest} (молчащий сервер).
 *
 * <p>{@code closeDuringRetryPauseSpillsBatch} — сентинел решения «закрытие не прерывает поток записи».
 * Поток записи — поток экспортёра, и прерывание на нём экспортёр читает как приказ остановиться, поэтому
 * тест проверяет, что после закрытия флаг прерывания у потока записи не выставлен: паузу закрытие будит
 * через {@code awaitClose}. До #124 то же прерывание стоило ещё и батча: спилл шёл на прерванном потоке,
 * {@code FileChannel} закрывался сам ({@code ClosedByInterruptException}). Теперь запись в буфер прерыванию не
 * подвержена, и {@code events.lost} эту регрессию больше не показывает — показывает только флаг.
 *
 * <p>Пауза перед повторной отправкой в тестах нарочно дольше дренажа. Запись, которая после закрытия
 * досыпает паузу, а не отказывает сразу, отдаёт батч уже закрытому спиллу — тоже {@code events.lost}.
 * С настройками по умолчанию паузы удваиваются от 0,5–1 с, и у сервера с его тремя повторами третья
 * пауза, 2–4 с, может оказаться дольше дренажа.
 *
 * <p>GitLab #124: прерывание потока записи в той же паузе. Пауза отказывает сразу, и декоратор кладёт батч
 * в спилл на уже прерванном потоке — экспортёр прерывает поток записи на форсированной остановке. Сентинел
 * к нему — закрытие в паузе: тот же отказ без прерывания.
 */
@DisplayName("LogstashStorage — закрытие и прерывание во время повтора отправки (#114, #124)")
class LogstashCloseDuringRetryTest {

    private static final String DESTINATION = "logstash";
    private static final int ITEMS = 5;
    private static final String SEND_FAILED_WILL_RETRY = "Failed to send batch to {} (attempt {}/{}, will retry): {}";

    @TempDir
    Path tempDir;

    @Test
    @Timeout(90)
    @DisplayName("Закрытие посреди паузы перед повторной отправкой: батч в спилле, а не в events.lost")
    void closeDuringRetryPauseSpillsBatch() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new ExportMetrics(registry);
        Logger storageLogger = mock(Logger.class);
        var storage = brokenConnectionStorage(TestPorts.closedPort(), storageLogger, metrics);
        var fallback = withSpill(storage, metrics, tempDir.resolve("spill"), DESTINATION);
        var writer = writeIntoRetryPause(fallback, storageLogger);

        assertTimeoutPreemptively(Duration.ofSeconds(10), fallback::close);
        writer.awaitFinished("запись, застигнутая закрытием в паузе, завершилась");

        assertFalse(writer.interruptedAfterWrite(), "закрытие будит паузу, не прерывая поток записи");
        assertEquals("Storage is closed", assertSpilled(registry, writer, ITEMS).getMessage(),
                "запись кончилась исключением закрытия");
    }

    @Test
    @Timeout(90)
    @DisplayName("Прерывание потока записи в паузе повтора: батч в спилле, флаг прерывания остаётся (#124)")
    void interruptDuringRetryPauseSpillsBatch() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new ExportMetrics(registry);
        Logger storageLogger = mock(Logger.class);
        var storage = brokenConnectionStorage(TestPorts.closedPort(), storageLogger, metrics);
        var fallback = withSpill(storage, metrics, tempDir.resolve("spill"), DESTINATION);
        var writer = writeIntoRetryPause(fallback, storageLogger);

        writer.interrupt();
        writer.awaitFinished("прерванная запись завершилась");

        // Курсор за спиллом держит экспортёр до replay — это закрепляет
        // EventLogExporterRpoTest#spilledBatchesHoldCursorUntilReplayThenAdvance.
        assertSpilled(registry, writer, ITEMS);
        assertTrue(writer.interruptedAfterWrite(), "флаг прерывания возвращается вызывающему");
        fallback.close();
    }

    @Test
    @Timeout(90)
    @DisplayName("Отказ закрытием посреди повтора хранит причину — отказ отправки")
    void closedFailureKeepsCauseChain() throws Exception {
        Logger storageLogger = mock(Logger.class);
        var storage = brokenConnectionStorage(TestPorts.closedPort(), storageLogger, null);

        List<EventLogItem> items = TestDataGenerator.generateBatch(ITEMS);
        // Запись синхронная: на потоке теста она держала бы его всю паузу повтора.
        var outcome = CompletableFuture.supplyAsync(() -> storage.writeEventLogDataAsync(items))
                .thenCompose(Function.identity());
        verify(storageLogger, timeout(10_000))
                .warn(eq(SEND_FAILED_WILL_RETRY), any(), any(), any(), any());
        storage.close();

        var ex = assertThrows(ExecutionException.class, () -> outcome.get(10, TimeUnit.SECONDS));
        var closed = assertInstanceOf(LogstashStorageException.class, ex.getCause());
        assertEquals("Storage is closed", closed.getMessage());
        var sendFailure = assertInstanceOf(IOException.class, rootCause(closed),
                "причина отказа — отказ отправки: " + closed);
        assertEquals("Broken pipe", sendFailure.getMessage());
    }

    /**
     * Хранилище на узле {@code localhost:port} с уже установленным соединением, отправка в которое падает,
     * как у соединения, оборванного узлом. Одна повторная отправка: неудача первой ведёт в
     * {@code resetAndBackoff}.
     */
    private LogstashStorage brokenConnectionStorage(int port, Logger storageLogger, ExportMetrics metrics) {
        var node = LogstashNode.builder().host("localhost:" + port).build();
        var settings = new LogstashStorageSettings();
        settings.setNodes(List.of(node));
        settings.setIndex("eventlog");
        settings.setSeparation("");
        settings.setMaximumRetries(1);
        // Пауза перед повторной отправкой 2,5–5 с — дольше дренажа закрытия.
        settings.setRetryBaseDelayMs(5_000L);
        settings.setMaxRetryTimeout(Duration.ofSeconds(30));
        settings.setBatchTimeout(Duration.ofSeconds(30));

        var brokenConnection = new LogstashStorage.LogstashConnection(new Socket(), new BrokenPipe(), node);
        return new LogstashStorage(settings,
                new LogstashCursorStorage(tempDir.resolve("cursor.json"), NOPLogger.NOP_LOGGER),
                storageLogger, metrics, brokenConnection);
    }

    /**
     * Запускает запись в хранилище, чья отправка падает, и ждёт, пока она уснёт в паузе перед повторной
     * отправкой.
     */
    private static WriterThread writeIntoRetryPause(FallbackEventLogWriter fallback, Logger storageLogger) {
        var writer = WriterThread.start(fallback, TestDataGenerator.generateBatch(ITEMS));
        verify(storageLogger, timeout(10_000))
                .warn(eq(SEND_FAILED_WILL_RETRY), any(), any(), any(), any());
        // С таймаутом поток записи ждёт только паузу перед повторной отправкой (awaitClose).
        await().atMost(5, TimeUnit.SECONDS).until(writer::isInTimedWait);
        return writer;
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** Поток, в который нельзя записать: соединение оборвано на той стороне. */
    private static final class BrokenPipe extends OutputStream {

        @Override
        public void write(int b) throws IOException {
            throw new IOException("Broken pipe");
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("Broken pipe");
        }
    }
}
