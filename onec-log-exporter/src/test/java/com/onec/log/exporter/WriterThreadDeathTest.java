package com.onec.log.exporter;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.WorkAdmission;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.invocation.Invocation;
import org.slf4j.Logger;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A writer thread that leaves its loop other than by shutdown breaks the session's writing, and the
 * session fails instead of living on without writers (GitLab #134, ADR-0013).
 *
 * <p>Before #134 such a session neither ended nor wrote: the reader filled the queue and blocked
 * there, holding its work-admission slot, and an {@link Error} left no line in the log at all. The
 * first scenario is that bench turned around.
 *
 * <p>The reader never runs dry, so only a full queue — or a stop — holds it. Where a scenario needs
 * the queue full at the moment the write breaks, the storage waits until the reader stops advancing.
 */
class WriterThreadDeathTest extends AbstractSessionDeathTest {

    private static final String DESTINATION = "loki";
    private static final int QUEUE_CAPACITY = PORTION * COLLECTED_FACTOR;

    /**
     * The bench of #134 turned around: a synchronous {@link Error} from the storage — as Logstash throws
     * one, sending on the writer thread — fails the session by itself. The work-admission slot comes back, the
     * batch the writer died on stays before the cursor and is accounted as discarded, not lost, and the
     * thread leaves one ERROR line without a stack trace: the manager logs that, with the failure.
     *
     * <p>Red on develop by timeout: the session never ended. Red if the producer kept reading past the
     * failure, or if the batch were confirmed as lost.
     */
    @Test
    @Timeout(30)
    @DisplayName("A synchronous Error fails the session, returns the slot and leaves the batch unconfirmed")
    void synchronousErrorFailsTheSession() throws Exception {
        var storage = new ScriptedStorage((call, batch) -> {
            awaitReaderStalled();
            throw new NoClassDefFoundError(LINKAGE);
        });
        var admission = new OneSlotAdmission();
        var exporter = exporter(storage);
        exporter.setWorkAdmission(admission);

        Throwable failure = runToEnd(exporter);

        assertInstanceOf(EventLogExporterException.class, failure);
        assertInstanceOf(NoClassDefFoundError.class, failure.getCause());
        assertEquals(LINKAGE, failure.getCause().getMessage());
        assertTrue(failure.getMessage().contains("NoClassDefFoundError"),
                "the wrapper names the Error for an Error without a message: " + failure.getMessage());

        assertEquals(1, admission.semaphore.availablePermits(), "the slot is back");
        assertEquals(admission.acquires.get(), admission.releases.get());

        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals(storage.batchSize(0), discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
        assertEquals(QUEUE_CAPACITY, discarded(ExportMetrics.DISCARD_REASON_SHUTDOWN),
                "with its only writer gone, the full queue is discarded at shutdown");
        assertTrue(storage.savedIds.isEmpty(), "nothing confirmed, the cursor stays: " + storage.savedIds);
        assertEquals(1, storage.calls.size(), "a broken write is not repeated");

        List<Invocation> errors = errorLines();
        assertEquals(1, errors.size(), "one line: " + errors);
        Object[] args = errors.getFirst().getArguments();
        assertEquals("Writer thread for {} stopped: {}: {}; the session fails", args[0]);
        // The destination comes from the storage's class name: ScriptedStorage → "scripted".
        assertEquals(List.of("scripted", "NoClassDefFoundError", LINKAGE), List.of(args).subList(1, 4));
        assertTrue(Arrays.stream(args).noneMatch(Throwable.class::isInstance),
                "no stack trace here — the manager logs it with the failure: " + Arrays.toString(args));
    }

    /**
     * An {@link Error} the storage reports in a failed future breaks the writing the same way, and the
     * retry layer does not repeat it: before #134 the {@code ExecutionException} around it was retried
     * {@code retry-attempts} times and the batch then lost, batch after batch.
     */
    @Test
    @Timeout(30)
    @DisplayName("An Error in a failed future is not retried and fails the session")
    void asynchronousErrorFailsTheSessionWithoutRetries() throws Exception {
        var storage = new ScriptedStorage((call, batch) ->
                CompletableFuture.failedFuture(new NoClassDefFoundError(LINKAGE)));
        var exporter = exporter(storage);

        Throwable failure = runToEnd(exporter);

        assertInstanceOf(EventLogExporterException.class, failure);
        assertInstanceOf(NoClassDefFoundError.class, failure.getCause());
        assertEquals(1, storage.calls.size(), "retry-attempts = 3, yet the Error is not repeated");
        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals(storage.batchSize(0), discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
    }

    /**
     * Through the spill decorator, which does not spill an {@link Error} and reports it wrapped in
     * {@code RetryExhaustedException}: the session fails, nothing lands in the buffer, nothing is lost.
     */
    @Test
    @Timeout(30)
    @DisplayName("An Error the spill decorator does not spill fails the session")
    void errorThroughTheSpillDecoratorFailsTheSession() throws Exception {
        var storage = new ScriptedStorage((call, batch) ->
                CompletableFuture.failedFuture(new NoClassDefFoundError(LINKAGE)));
        Logger decoratorLogger = mock(Logger.class);
        Throwable failure;
        try (var spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> CircuitBreaker.State.OPEN, 60, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION, decoratorLogger)) {
            failure = runToEnd(new EventLogExporter(settings, fallback, fallback, readerFactory,
                    logger, metrics));
            assertTrue(spillWriter.listSpillFiles().isEmpty(), "an Error is not spilled");
        }

        assertInstanceOf(EventLogExporterException.class, failure);
        assertNotNull(ExceptionUtils.findCause(failure, NoClassDefFoundError.class), "cause: " + failure);
        assertEquals(1, storage.calls.size());
        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals(storage.batchSize(0), discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));

        // The decorator names the Error, but leaves its stack trace to the manager, which logs it once
        // with the failure.
        List<Invocation> decoratorErrors = errorLines(decoratorLogger);
        assertEquals(1, decoratorErrors.size(), "one line: " + decoratorErrors);
        Object[] args = decoratorErrors.getFirst().getArguments();
        assertEquals("Write failed with an Error, {} items not spilled: {}: {}", args[0]);
        assertEquals(List.of("NoClassDefFoundError", LINKAGE), List.of(args).subList(2, 4));
        assertTrue(Arrays.stream(args).noneMatch(Throwable.class::isInstance),
                "no stack trace from the decorator: " + Arrays.toString(args));
    }

    /**
     * An {@link Error} a storage wrapped in an exception of its own — as the HTTP storages and ES/OS do
     * once their own retries run out — is that storage's failure, not one the write reports. The
     * decorator spills the batch, the batch holds the cursor, and the session lives on.
     *
     * <p>Red if the exporter dug the {@code Error} out from under the spill: it failed the session on a
     * batch already in the buffer, which the next session then re-read while the replay delivered it
     * too — counted as spilled and as discarded at once.
     */
    @Test
    @Timeout(30)
    @DisplayName("An Error a storage wrapped in its own exception is spilled, not a session failure")
    void errorWrappedByTheStorageIsSpilled() throws Exception {
        var storage = new ScriptedStorage((call, batch) -> call == 0 ? wrappedError() : null);
        var failure = new AtomicReference<Throwable>();
        try (var spillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, DESTINATION, metrics);
             var replayService = new SpillReplayService(spillWriter, storage,
                     () -> CircuitBreaker.State.OPEN, 60, DESTINATION, metrics);
             var fallback = new FallbackEventLogWriter(storage, spillWriter, replayService,
                     metrics, DESTINATION)) {
            var exporter = new EventLogExporter(settings, fallback, fallback, readerFactory, logger, metrics);
            AtomicBoolean token = new AtomicBoolean(false);
            Thread session = start(exporter, token, failure);

            await().atMost(10, SECONDS).until(() -> storage.calls.size() > 1);
            token.set(true);
            session.join(15_000);
            assertFalse(session.isAlive());
            assertEquals(1, spillWriter.listSpillFiles().size(), "the batch is in the buffer");
            exporter.close();
        }

        assertNull(failure.get(), "a spilled batch does not fail the session");
        assertEquals(storage.batchSize(0), counterTotal("onec.log.events.spilled"));
        assertEquals(0L, discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT), "the spilled batch is not abandoned");
        assertTrue(storage.savedIds.isEmpty(), "the spilled batch holds the cursor: " + storage.savedIds);
    }

    /**
     * Without the spill buffer the same wrapped {@link Error} is an ordinary failed write: retried, then
     * lost — the session does not fail on it, as before #134.
     *
     * <p>That is what any storage that wraps such an {@code Error} gets. The HTTP storages and ES/OS wrap
     * one today (#129); once they pass it through instead, theirs reaches the exporter as the cause of a
     * failed future and fails the session — and this test still holds for a storage that wraps.
     */
    @Test
    @Timeout(30)
    @DisplayName("Without spill, an Error a storage wrapped is retried and lost, not a session failure (#129)")
    void errorWrappedByTheStorageWithoutSpillIsAnOrdinaryFailure() throws Exception {
        var storage = new ScriptedStorage((call, batch) -> call < 3 ? wrappedError() : null);
        var exporter = exporter(storage);
        AtomicBoolean token = new AtomicBoolean(false);
        var failure = new AtomicReference<Throwable>();
        Thread session = start(exporter, token, failure);

        await().atMost(10, SECONDS).until(() -> counterTotal("onec.log.events.lost") > 0);
        token.set(true);
        session.join(15_000);
        exporter.close();

        assertFalse(session.isAlive());
        assertNull(failure.get(), "a wrapped Error is the storage's failure, not the session's");
        assertEquals(storage.calls.get(0), storage.calls.get(2), "retried like any failed write");
        assertEquals(storage.batchSize(0), counterTotal("onec.log.events.lost"));
        assertEquals(0L, discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
    }

    /**
     * A failure that escapes the retry layer — a broken meter after the write succeeded — stops the
     * writer just as an {@link Error} does. The batch was written, so it stays written: the cursor
     * moves past it, and only the session fails.
     */
    @Test
    @Timeout(30)
    @DisplayName("A failure escaping the retry layer fails the session; a written batch stays written")
    void failureEscapingTheRetryLayerFailsTheSession() throws Exception {
        var storage = new ScriptedStorage((call, batch) -> null);
        var brokenMeter = new ExportMetrics(registry) {
            @Override
            public void recordExport(String destination, int count, long durationMs) {
                throw new IllegalStateException("broken meter");
            }
        };
        var exporter = new EventLogExporter(settings, storage, storage, readerFactory, logger, brokenMeter);

        Throwable failure = runToEnd(exporter);

        assertInstanceOf(EventLogExporterException.class, failure);
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertEquals(1, storage.calls.size());
        assertEquals(List.of(storage.lastId(0)), storage.savedIds, "the written batch is confirmed");
        assertEquals(0L, discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
    }

    /**
     * One writer of two dies: the whole session fails — the other would only carry it until the same
     * {@link Error} took it as well — and it closes the usual way, the survivor draining the queue
     * within the graceful timeout instead of the queue being discarded.
     *
     * <p>Red by timeout if partial death did not fail the session: the survivor would write forever.
     */
    @Test
    @Timeout(30)
    @DisplayName("One dead writer of two fails the session; the survivor drains the queue")
    void oneDeadWriterOfTwoFailsTheSession() throws Exception {
        when(settings.getWritingMaxDop()).thenReturn(2);
        // Each writer takes its first batch at once; both wait for the queue to fill, so the survivor
        // has a full queue to drain once the other one dies.
        var storage = new ScriptedStorage((call, batch) -> {
            if (call < 2) {
                awaitReaderStalled();
            }
            if (call == 0) {
                throw new NoClassDefFoundError(LINKAGE);
            }
            return null;
        });

        Throwable failure = runToEnd(exporter(storage));

        assertInstanceOf(EventLogExporterException.class, failure);
        assertEquals(0L, discarded(ExportMetrics.DISCARD_REASON_SHUTDOWN), "the survivor drained the queue");
        long drained = storage.calls.stream().skip(2).mapToLong(List::size).sum();
        assertTrue(drained >= QUEUE_CAPACITY, "the queue the survivor drained: " + drained);
        assertEquals(storage.batchSize(0), discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
    }

    /**
     * An {@link Error} in the drain of a session that is stopping anyway — here the forced drain after
     * the deadline — does not fail it: a stop that met an {@code Error} is still a stop. The line carries
     * the stack trace, since nobody else reports it; the batch is abandoned, this thread's drain ends,
     * and what is still queued is discarded at shutdown.
     */
    @Test
    @Timeout(30)
    @DisplayName("An Error in the drain of a stopping session does not fail it")
    void errorInTheDrainOfAStoppingSessionDoesNotFailIt() throws Exception {
        var storage = new ScriptedStorage((call, batch) -> {
            if (call == 0) {
                return new CompletableFuture<>(); // hangs until the forced shutdown interrupts the wait
            }
            throw new NoClassDefFoundError(LINKAGE);
        });
        var exporter = exporter(storage);
        AtomicBoolean token = new AtomicBoolean(false);
        var failure = new AtomicReference<Throwable>();
        Thread session = start(exporter, token, failure);

        await().atMost(10, SECONDS).until(() -> !storage.calls.isEmpty());
        awaitReaderStalled();
        token.set(true);
        session.join(15_000);
        exporter.close();

        assertFalse(session.isAlive());
        assertNull(failure.get(), "a stopped session does not fail on an Error in its drain");
        assertEquals(2, storage.calls.size(), "the drain ends at the Error");
        assertEquals(storage.batchSize(0) + storage.batchSize(1), discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
        assertEquals(QUEUE_CAPACITY - storage.batchSize(1), discarded(ExportMetrics.DISCARD_REASON_SHUTDOWN));
        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertTrue(errorLines().stream().anyMatch(i -> i.getArguments()[0].equals(
                        "Writer thread for {} stopped during shutdown")
                        && Arrays.stream(i.getArguments()).anyMatch(NoClassDefFoundError.class::isInstance)),
                "the drain's Error is logged with its stack trace: " + errorLines());
    }

    /**
     * A metric that throws in the forced drain, after the write itself succeeded, leaves the batch
     * written: the line says what threw and when, and does not tell the operator the events were not
     * delivered.
     */
    @Test
    @Timeout(30)
    @DisplayName("A metric throwing in the drain after the write does not report the batch undelivered")
    void metricThrowingInTheDrainLeavesTheBatchWritten() throws Exception {
        var storage = new ScriptedStorage((call, batch) ->
                call == 0 ? new CompletableFuture<>() : null); // the first hangs until the forced shutdown
        var brokenMeter = new ExportMetrics(registry) {
            @Override
            public void recordExport(String destination, int count, long durationMs) {
                throw new IllegalStateException("broken meter");
            }
        };
        var exporter = new EventLogExporter(settings, storage, storage, readerFactory, logger, brokenMeter);
        AtomicBoolean token = new AtomicBoolean(false);
        var failure = new AtomicReference<Throwable>();
        Thread session = start(exporter, token, failure);

        await().atMost(10, SECONDS).until(() -> !storage.calls.isEmpty());
        awaitReaderStalled();
        token.set(true);
        session.join(15_000);
        exporter.close();

        assertFalse(session.isAlive());
        assertNull(failure.get(), "a stopped session does not fail on its drain");
        assertTrue(storage.calls.size() > 1, "the drain wrote: " + storage.calls.size());
        assertEquals(storage.batchSize(0), discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT),
                "only the hung batch is abandoned; the drained ones stay written");
        List<String> formats = errorLines().stream().map(i -> (String) i.getArguments()[0]).toList();
        assertTrue(formats.stream().noneMatch(f -> f.startsWith("Unexpected write failure during drain")),
                "a written batch is not reported undelivered: " + formats);
        assertTrue(errorLines().stream().anyMatch(i -> i.getArguments()[0].equals(
                        "Unexpected failure during drain after the write of {} items to {} ended {}")
                        && "WRITTEN".equals(String.valueOf(i.getArguments()[3]))),
                "the line names the settled outcome: " + errorLines());
    }

    /**
     * A stop begins when the caller raises the token, not when the pipeline gets round to shutting the
     * writers down: an {@link Error} in between belongs to the stop and does not fail the session — a
     * configuration reload must not paint the exporter as failing. The reader is held, so the producer
     * cannot notice the token and shut the writers down before the write breaks.
     */
    @Test
    @Timeout(30)
    @DisplayName("An Error after the caller's token is up, before the writers are shut down, does not fail the session")
    void errorAfterTheTokenIsUpDoesNotFailTheSession() throws Exception {
        var writing = new CountDownLatch(1);
        var writeGate = new CountDownLatch(1);
        var readGate = new CountDownLatch(1);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int n = readCount.incrementAndGet();
            if (n == 3) {
                assertTrue(readGate.await(10, SECONDS));
            }
            return item(n);
        });
        var storage = new ScriptedStorage((call, batch) -> {
            writing.countDown();
            awaitGate(writeGate);
            throw new NoClassDefFoundError(LINKAGE);
        });
        var exporter = exporter(storage);
        AtomicBoolean token = new AtomicBoolean(false);
        var failure = new AtomicReference<Throwable>();
        Thread session = start(exporter, token, failure);

        assertTrue(writing.await(10, SECONDS));
        await().atMost(10, SECONDS).until(() -> readCount.get() >= 3);
        token.set(true);
        writeGate.countDown();
        await().atMost(10, SECONDS).until(() -> !errorLines().isEmpty());
        readGate.countDown();
        session.join(15_000);
        exporter.close();

        assertFalse(session.isAlive());
        assertNull(failure.get(), "an Error after the token is up belongs to the stop");
        assertTrue(errorLines().stream().anyMatch(i -> i.getArguments()[0].equals(
                        "Writer thread for {} stopped during shutdown")
                        && Arrays.stream(i.getArguments()).anyMatch(NoClassDefFoundError.class::isInstance)),
                "logged as a stop, with its stack trace: " + errorLines());
    }

    /**
     * Nothing interrupts a writer outside shutdown today, but if something did, a writer would be gone
     * all the same: the session fails rather than run on without it, and the thread stops without
     * draining, as on an {@link Error}.
     */
    @Test
    @Timeout(30)
    @DisplayName("A writer interrupted outside shutdown fails the session")
    void writerInterruptedOutsideShutdownFailsTheSession() throws Exception {
        var writerThread = new AtomicReference<Thread>();
        var storage = new ScriptedStorage((call, batch) -> {
            if (call == 0) {
                writerThread.set(Thread.currentThread());
                return new CompletableFuture<>();
            }
            return null;
        });
        var exporter = exporter(storage);
        var failure = new AtomicReference<Throwable>();
        Thread session = start(exporter, new AtomicBoolean(false), failure);

        await().atMost(10, SECONDS).until(() -> writerThread.get() != null);
        awaitReaderStalled();
        writerThread.get().interrupt();
        session.join(15_000);
        exporter.close();

        assertFalse(session.isAlive());
        assertInstanceOf(EventLogExporterException.class, failure.get());
        assertInstanceOf(IllegalStateException.class, failure.get().getCause());
        assertEquals(storage.batchSize(0), discarded(ExportMetrics.DISCARD_REASON_IN_FLIGHT));
        assertEquals(1, storage.calls.size(), "the interrupted writer does not drain the queue");
        assertEquals(QUEUE_CAPACITY, discarded(ExportMetrics.DISCARD_REASON_SHUTDOWN),
                "with its only writer gone, the full queue is discarded at shutdown");
    }

    /**
     * An {@link Error} from closing the writer reaches the caller of {@code close()}: on its own it
     * would end the closer thread with a trace on {@code System.err} only, and {@code close()} would
     * report success for a writer that never closed.
     */
    @Test
    @Timeout(30)
    @DisplayName("An Error from closing the writer is reported by close()")
    void errorFromClosingTheWriterIsReported() {
        EventLogWriter writer = new EventLogWriter() {
            @Override
            public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void close() {
                throw new NoClassDefFoundError(LINKAGE);
            }
        };
        var exporter = new EventLogExporter(settings, writer, null, readerFactory, logger, metrics);

        var thrown = assertThrows(EventLogExporterException.class, exporter::close);
        assertNotNull(ExceptionUtils.findCause(thrown, NoClassDefFoundError.class), "cause: " + thrown);
    }

    // --- helpers -------------------------------------------------------------------------------------

    /** Waits until the reader stops advancing: the queue is full, and the producer holds one more. */
    private void awaitReaderStalled() {
        await().atMost(10, SECONDS).pollInterval(100, TimeUnit.MILLISECONDS).until(new Callable<>() {
            private int last = -1;

            @Override
            public Boolean call() {
                int now = readCount.get();
                boolean stalled = now == last;
                last = now;
                return stalled;
            }
        });
    }

    /** What the HTTP storages and ES/OS report once their own retries run out on an {@link Error}. */
    private static CompletableFuture<Void> wrappedError() {
        return CompletableFuture.failedFuture(new StorageException(
                "Failed to send payload after 3 retries", new NoClassDefFoundError(LINKAGE)));
    }

    /** Waits on a gate from inside a storage script, which cannot throw a checked exception. */
    private static void awaitGate(CountDownLatch gate) {
        try {
            assertTrue(gate.await(10, SECONDS), "the gate never opened");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Storage with an in-memory persisted cursor. {@code script} gets the call's index and the batch:
     * {@code null} accepts the batch; a future, or a throw, is its outcome.
     */
    private static final class ScriptedStorage
            implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter {

        private final BiFunction<Integer, List<EventLogItem>, @Nullable CompletableFuture<Void>> script;
        final List<List<EventLogItem>> calls = new CopyOnWriteArrayList<>();
        final List<Long> savedIds = new CopyOnWriteArrayList<>();
        private final AtomicReference<EventLogPosition> saved = new AtomicReference<>();

        ScriptedStorage(BiFunction<Integer, List<EventLogItem>, @Nullable CompletableFuture<Void>> script) {
            this.script = script;
        }

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            List<EventLogItem> batch = List.copyOf(entities);
            int call;
            synchronized (calls) {
                call = calls.size();
                calls.add(batch);
            }
            CompletableFuture<Void> outcome = script.apply(call, batch);
            return outcome != null ? outcome : CompletableFuture.completedFuture(null);
        }

        long batchSize(int call) {
            return calls.get(call).size();
        }

        long lastId(int call) {
            return calls.get(call).getLast().getId();
        }

        @Override
        public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
            saved.set(position);
            savedIds.add(position.getId());
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
            return CompletableFuture.completedFuture(saved.get());
        }

        @Override
        public void close() {
            // nothing to release
        }
    }

    /** One slot, like a manager with max-concurrent-exporters = 1. */
    private static final class OneSlotAdmission implements WorkAdmission {
        final Semaphore semaphore = new Semaphore(1);
        final AtomicInteger acquires = new AtomicInteger();
        final AtomicInteger releases = new AtomicInteger();
        private final AtomicBoolean held = new AtomicBoolean();

        @Override
        public boolean acquire(CancellationToken token) throws InterruptedException {
            while (!token.isCancellationRequested()) {
                if (semaphore.tryAcquire(20, TimeUnit.MILLISECONDS)) {
                    held.set(true);
                    acquires.incrementAndGet();
                    return true;
                }
            }
            return false;
        }

        @Override
        public void release() {
            if (held.compareAndSet(true, false)) {
                releases.incrementAndGet();
                semaphore.release();
            }
        }
    }
}
