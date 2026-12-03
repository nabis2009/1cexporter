package com.onec.log.exporter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.CapturedLog;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.invocation.Invocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntFunction;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * The cursor persister's worker dying outside shutdown fails the session, as a writer thread's death
 * does (GitLab #138, ADR-0015).
 *
 * <p>Before #138 the worker died with a trace in {@code System.err} only. The session wrote on with the
 * cursor standing still, and the persister kept accepting watermarks, so what writes lost from then on
 * was counted in {@code events.lost} although the next session re-reads it.
 */
class CursorPersisterDeathTest extends AbstractSessionDeathTest {

    /**
     * A synchronous {@link Error} from the cursor save kills the persister, and the session fails on it
     * by itself: {@code start()} throws, naming the cursor and the {@code Error}, with the {@code Error}
     * as the cause. The worker leaves one ERROR line without a stack trace — the manager logs that,
     * with the failure.
     *
     * <p>Red on develop by timeout: the session wrote on and never ended.
     */
    @Test
    @Timeout(30)
    @DisplayName("The persister's death fails the session")
    void persisterDeathFailsTheSession() throws Exception {
        var storage = new ScriptedStorage(_ -> null, _ -> {
            throw new NoClassDefFoundError(LINKAGE);
        });
        var exporter = exporter(storage);

        Throwable failure = runToEnd(exporter);

        assertInstanceOf(EventLogExporterException.class, failure);
        assertEquals("Saving the cursor for scripted broke on NoClassDefFoundError; the session fails",
                failure.getMessage());
        assertInstanceOf(NoClassDefFoundError.class, failure.getCause());
        assertEquals(LINKAGE, failure.getCause().getMessage());

        List<Invocation> errors = errorLines();
        assertEquals(1, errors.size(), "one line: " + errors);
        Object[] args = errors.getFirst().getArguments();
        assertEquals("Cursor watermark persister for {} stopped: {}: {}; the session fails", args[0]);
        assertEquals(List.of("scripted", "NoClassDefFoundError", LINKAGE), List.of(args).subList(1, 4));
        assertTrue(Arrays.stream(args).noneMatch(Throwable.class::isInstance),
                "no stack trace here — the manager logs it with the failure");
    }

    /**
     * After the persister's death nothing moves the cursor, so a batch lost from then on is re-read by
     * the next session: it is discarded as {@code cursor_held}, not counted lost.
     *
     * <p>The second write fails only once the death is logged: from then on the persister turns new
     * watermarks away. The session is stopped by its token once the loss is confirmed, so the check
     * does not depend on the session failing by itself.
     *
     * <p>Red on develop: the dead persister kept accepting watermarks, and the loss was counted in
     * {@code events.lost}. No death was logged there, so the gate gives up and the write fails anyway.
     */
    @Test
    @Timeout(60)
    @DisplayName("A loss confirmed after the persister's death is held, not lost")
    void lossAfterThePersisterDeathIsHeldNotLost() throws Exception {
        var storage = new ScriptedStorage(call -> {
            if (call == 0) {
                return null;
            }
            if (call == 1) {
                awaitDeathLogged();
            }
            return CompletableFuture.failedFuture(new IllegalStateException("rejected"));
        }, _ -> {
            throw new NoClassDefFoundError(LINKAGE);
        });
        var exporter = exporter(storage);
        var token = new AtomicBoolean(false);
        var failure = new AtomicReference<Throwable>();

        Thread session = start(exporter, token, failure);
        await().atMost(30, SECONDS).dontCatchUncaughtExceptions().until(() ->
                counterTotal("onec.log.events.lost") + discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD) > 0);
        token.set(true);
        session.join(15_000);
        assertFalse(session.isAlive(), "the session must stop");
        exporter.close();

        assertEquals(0L, counterTotal("onec.log.events.lost"), "nothing passes the cursor after the death");
        assertTrue(discarded(ExportMetrics.DISCARD_REASON_CURSOR_HELD) > 0,
                "the lost batch is held for the next session");
        assertNotNull(failure.get(), "the death failed the session before the token");
        assertInstanceOf(NoClassDefFoundError.class, failure.get().getCause());
    }

    /**
     * A death during the stop does not fail the session, by the rule a writer thread's death follows:
     * the stop begins with the caller's token. The line carries the stack trace then, since nobody else
     * reports it.
     *
     * <p>The second write waits for the token, so a watermark is confirmed — and saved, and the save
     * dies — only once the stop has begun; without the gate everything could be saved before it, and
     * nothing would die.
     *
     * <p>Red on develop: no line at all — the worker died with a trace in {@code System.err} only.
     */
    @Test
    @Timeout(30)
    @DisplayName("The persister's death during the stop does not fail the session")
    void persisterDeathDuringTheStopDoesNotFailTheSession() throws Exception {
        var token = new AtomicBoolean(false);
        var saves = new AtomicInteger();
        var storage = new ScriptedStorage(call -> {
            if (call == 1) {
                await().atMost(10, SECONDS).until(token::get);
            }
            return null;
        }, _ -> {
            saves.incrementAndGet();
            if (token.get()) {
                throw new NoClassDefFoundError(LINKAGE);
            }
            return null;
        });
        var exporter = exporter(storage);
        var failure = new AtomicReference<Throwable>();

        Thread session = start(exporter, token, failure);
        await().atMost(10, SECONDS).until(() -> saves.get() > 0);
        token.set(true);
        session.join(15_000);
        assertFalse(session.isAlive(), "the session must stop");
        exporter.close();

        assertNull(failure.get(), "a stop is still a stop");
        List<Invocation> errors = errorLines();
        assertEquals(1, errors.size(), "one line: " + errors);
        Object[] args = errors.getFirst().getArguments();
        assertEquals("Cursor watermark persister for {} stopped during shutdown", args[0]);
        assertInstanceOf(NoClassDefFoundError.class, args[args.length - 1], "with the stack trace");
    }

    /**
     * The persister's lines name the infobase as the writer threads' lines do: its worker runs in the
     * session's export context. Seen on the WARN line of a failed save attempt and on the ERROR line of
     * the death that follows. The death line is awaited quietly and the session stopped by its token,
     * so on develop, where no death line comes, the test fails on the WARN line's MDC.
     *
     * <p>Red on develop: the lines had no MDC.
     */
    @Test
    @Timeout(30)
    @DisplayName("The persister's lines carry the session's MDC")
    void persisterLinesCarryTheSessionMdc() throws Exception {
        String loggerName = "test." + CursorPersisterDeathTest.class.getName();
        var saves = new AtomicInteger();
        var storage = new ScriptedStorage(_ -> null, _ -> {
            if (saves.getAndIncrement() == 0) {
                return CompletableFuture.failedFuture(new IllegalStateException("cursor storage down"));
            }
            throw new NoClassDefFoundError(LINKAGE);
        });
        var context = new ExportContext("exp-cursor", "TestDB", "00000001.lgp", StorageType.LOKI);
        var token = new AtomicBoolean(false);

        try (var log = CapturedLog.of(loggerName)) {
            var exporter = exporter(storage, LoggerFactory.getLogger(loggerName), context);

            Thread session = start(exporter, token, new AtomicReference<>());
            try {
                await().atMost(10, SECONDS).dontCatchUncaughtExceptions().until(() -> !deathLines(log).isEmpty());
            } catch (ConditionTimeoutException _) {
                // no death line: the WARN line below fails the test all the same
            }
            token.set(true);
            session.join(15_000);
            assertFalse(session.isAlive(), "the session must stop");
            exporter.close();

            List<ILoggingEvent> failedSaves = failedSaves(log);
            assertFalse(failedSaves.isEmpty(), "a failed save attempt must be logged");
            assertEquals("TestDB", failedSaves.getFirst().getMDCPropertyMap().get(MdcContextManager.KEY_DATABASE_NAME));
            List<ILoggingEvent> deaths = deathLines(log);
            assertEquals(1, deaths.size(), "one death line: " + deaths);
            assertEquals("TestDB", deaths.getFirst().getMDCPropertyMap().get(MdcContextManager.KEY_DATABASE_NAME));
        }
    }

    /**
     * GitLab #151: когда сессию уже уронила одна часть (персистер), а до {@code writerExecutor.shutdown()}
     * ломается вторая (поток записи), {@code start()} бросает причину первой, а проигравшая часть пишет
     * свой стектрейс в ERROR с текстом «stopped after the session had already failed».
     */
    @Test
    @Timeout(30)
    @DisplayName("Second failure before shutdown logs its stack trace (#151)")
    void secondFailureLogsItsStackTraceWhenSessionAlreadyFailed() throws Exception {
        CountDownLatch persisterFailed = new CountDownLatch(1);
        CountDownLatch writerFailed = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        var persisterError = new NoClassDefFoundError("persister-boom");
        var writerError = new LinkageError("writer-boom");

        // Feed two batches (2 * PORTION items), then hold the producer inside the reader until both parts fail.
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int n = readCount.incrementAndGet();
            if (n > PORTION * 2) {
                releaseReader.await(10, SECONDS);
            }
            return item(n);
        });

        var storage = new ScriptedStorage(
                call -> {
                    if (call == 0) {
                        return CompletableFuture.completedFuture(null);
                    }
                    try {
                        persisterFailed.await(10, SECONDS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    throw writerError;
                },
                _ -> {
                    throw persisterError;
                }
        );

        String loggerName = "test.second.failure." + System.nanoTime();
        Logger capturedLogger = LoggerFactory.getLogger(loggerName);
        try (CapturedLog log = CapturedLog.of(loggerName)) {
            var context = new ExportContext("exp-second", "TestDB", "00000001.lgp", StorageType.CLICKHOUSE);
            var exp = exporter(storage, capturedLogger, context);

            var sessionFailure = new AtomicReference<Throwable>();
            Thread session = start(exp, new AtomicBoolean(false), sessionFailure);

            await().atMost(10, SECONDS).dontCatchUncaughtExceptions().until(() -> {
                boolean pDead = log.events(Level.ERROR).stream()
                        .anyMatch(e -> e.getMessage().startsWith("Cursor watermark persister for"));
                if (pDead) {
                    persisterFailed.countDown();
                }
                boolean wDead = log.events(Level.ERROR).stream()
                        .anyMatch(e -> e.getMessage().startsWith("Writer thread for"));
                if (wDead) {
                    writerFailed.countDown();
                }
                return pDead && wDead;
            });
            releaseReader.countDown();
            session.join(15_000);
            assertFalse(session.isAlive(), "session must finish");
            exp.close();

            Throwable thrown = sessionFailure.get();
            assertInstanceOf(EventLogExporterException.class, thrown);
            assertEquals(persisterError, thrown.getCause(), "first failure wins sessionFailure");

            ILoggingEvent writerLine = log.events(Level.ERROR).stream()
                    .filter(e -> e.getMessage().startsWith("Writer thread for"))
                    .findFirst()
                    .orElseThrow();
            assertTrue(writerLine.getFormattedMessage().contains("stopped after the session had already failed"),
                    "second failure line: " + writerLine.getFormattedMessage());
            assertNotNull(writerLine.getThrowableProxy(),
                    "second failure must carry its stack trace so it is not lost");
            assertEquals("writer-boom", writerLine.getThrowableProxy().getMessage());
        }
    }

    // --- helpers -------------------------------------------------------------------------------------

    private EventLogExporter exporter(ScriptedStorage storage, Logger log, ExportContext context) {
        return new EventLogExporter(settings, storage, storage, readerFactory, log, metrics, context);
    }

    /**
     * Waits, inside a write, until the persister's death is logged. Gives up quietly: before #138 no
     * line ever came, and the write has to go on there too. Exceptions escaping other threads are left
     * alone — the worker that died of one is the point.
     */
    private void awaitDeathLogged() {
        try {
            await().atMost(10, SECONDS).dontCatchUncaughtExceptions().until(() -> !errorLines().isEmpty());
        } catch (ConditionTimeoutException _) {
            // no death logged: the write fails all the same
        }
    }

    private static List<ILoggingEvent> failedSaves(CapturedLog log) {
        return log.events(Level.WARN).stream()
                .filter(e -> e.getMessage().startsWith("Failed to persist cursor watermark"))
                .toList();
    }

    private static List<ILoggingEvent> deathLines(CapturedLog log) {
        return log.events(Level.ERROR).stream()
                .filter(e -> e.getMessage().startsWith("Cursor watermark persister for"))
                .toList();
    }

    /**
     * Storage with scripted writes and cursor saves. {@code writes} gets the write call's index,
     * {@code saves} the position: {@code null} succeeds; a future, or a throw, is the outcome.
     */
    private static final class ScriptedStorage
            implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter {

        private final IntFunction<CompletableFuture<Void>> writes;
        private final Function<EventLogPosition, CompletableFuture<Void>> saves;
        private final AtomicInteger calls = new AtomicInteger();

        ScriptedStorage(IntFunction<CompletableFuture<Void>> writes,
                        Function<EventLogPosition, CompletableFuture<Void>> saves) {
            this.writes = writes;
            this.saves = saves;
        }

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            int call = calls.getAndIncrement();
            CompletableFuture<Void> outcome = writes.apply(call);
            return outcome != null ? outcome : CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
            CompletableFuture<Void> outcome = saves.apply(position);
            return outcome != null ? outcome : CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}
