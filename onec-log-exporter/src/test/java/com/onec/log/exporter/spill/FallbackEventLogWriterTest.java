package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.slf4j.Logger;
import org.slf4j.helpers.NOPLogger;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FallbackEventLogWriterTest {

    @TempDir
    Path tempDir;

    private EventLogWriter primaryWriter;
    private DiskSpillWriter spillWriter;
    private SpillReplayService replayService;
    private FallbackEventLogWriter fallbackWriter;

    private static final Path SPILL_FILE = Path.of("/tmp/spill-test-1-1.jsonl");

    @BeforeEach
    void setUp() throws IOException {
        primaryWriter = mock(EventLogWriter.class);
        spillWriter = mock(DiskSpillWriter.class);
        replayService = mock(SpillReplayService.class);
        // write() now returns the spill file path; a successful spill must return non-null so the
        // fallback throws SpilledToBufferException (carrying the path). Lenient: not every test spills.
        lenient().when(spillWriter.write(anyList())).thenReturn(SPILL_FILE);
        fallbackWriter = new FallbackEventLogWriter(primaryWriter, spillWriter, replayService);
    }

    @Test
    void shouldDelegateToPrimaryOnSuccess() throws ExecutionException, InterruptedException {
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        when(primaryWriter.writeEventLogDataAsync(items))
                .thenReturn(CompletableFuture.completedFuture(null));

        fallbackWriter.writeEventLogDataAsync(items).get();

        verify(primaryWriter).writeEventLogDataAsync(items);
        verifyNoInteractions(spillWriter);
    }

    /**
     * The relative count behind quarantine (ADR-0008) needs to know when the storage takes data: a
     * successful fresh write is one such signal, a failed one must not be.
     */
    @Test
    void shouldReportAcceptanceToReplayOnlyOnPrimarySuccess() throws Exception {
        List<EventLogItem> accepted = TestDataGenerator.generateBatch(5);
        List<EventLogItem> rejected = TestDataGenerator.generateBatch(3);
        when(primaryWriter.writeEventLogDataAsync(accepted))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(primaryWriter.writeEventLogDataAsync(rejected))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("400 Bad Request")));

        fallbackWriter.writeEventLogDataAsync(accepted).get();
        assertThrows(ExecutionException.class, () -> fallbackWriter.writeEventLogDataAsync(rejected).get());

        verify(replayService, times(1)).recordAcceptance();
    }

    @Test
    void shouldSpillToDiskAndThrowWhenPrimaryFailsWithRetryExhausted() throws Exception {
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        when(primaryWriter.writeEventLogDataAsync(items))
                .thenReturn(CompletableFuture.failedFuture(new RetryExhaustedException("All retries failed")));

        CompletableFuture<Void> result = fallbackWriter.writeEventLogDataAsync(items);
        ExecutionException ex = assertThrows(ExecutionException.class, result::get);
        Throwable spilled = unwrapCompletionException(ex.getCause());
        assertInstanceOf(SpilledToBufferException.class, spilled);
        // The spill file path must be carried so the exporter can hold the watermark for this batch.
        assertEquals(SPILL_FILE, ((SpilledToBufferException) spilled).getSpillFile());

        verify(spillWriter).write(items);
    }

    @Test
    void shouldSpillToDiskAndThrowWhenPrimaryFailsWithCircuitBreakerOpen() throws Exception {
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        when(primaryWriter.writeEventLogDataAsync(items))
                .thenReturn(CompletableFuture.failedFuture(
                        new CircuitBreakerOpenException("test", Duration.ofSeconds(30))));

        CompletableFuture<Void> result = fallbackWriter.writeEventLogDataAsync(items);
        ExecutionException ex = assertThrows(ExecutionException.class, result::get);
        assertInstanceOf(SpilledToBufferException.class, unwrapCompletionException(ex.getCause()));

        verify(spillWriter).write(items);
    }

    @Test
    void shouldSpillToDiskOnAsyncFailureWithRetryExhausted() throws Exception {
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        CompletableFuture<Void> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RetryExhaustedException("Async retry failed"));

        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(failedFuture);

        CompletableFuture<Void> result = fallbackWriter.writeEventLogDataAsync(items);
        ExecutionException ex = assertThrows(ExecutionException.class, result::get);
        assertInstanceOf(SpilledToBufferException.class, unwrapCompletionException(ex.getCause()));

        verify(spillWriter).write(items);
    }

    @Test
    void shouldSpillToDiskOnAsyncFailureWithCircuitBreakerOpen() throws Exception {
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        CompletableFuture<Void> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(
                new CircuitBreakerOpenException("test", Duration.ofSeconds(30)));

        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(failedFuture);

        CompletableFuture<Void> result = fallbackWriter.writeEventLogDataAsync(items);
        ExecutionException ex = assertThrows(ExecutionException.class, result::get);
        assertInstanceOf(SpilledToBufferException.class, unwrapCompletionException(ex.getCause()));

        verify(spillWriter).write(items);
    }

    @Test
    void shouldDelegatePositionReaderToPrimary() throws Exception {
        interface WriterWithPosition extends EventLogWriter, EventLogPositionReader {}

        var combinedWriter = mock(WriterWithPosition.class);
        var positionReader = (EventLogPositionReader) combinedWriter;

        EventLogPosition position = new EventLogPosition("test.lgp", 100L, 10L, 1L);
        when(positionReader.readEventLogPositionAsync())
                .thenReturn(CompletableFuture.completedFuture(position));

        try (var writerWithPosition = new FallbackEventLogWriter(combinedWriter, spillWriter, replayService)) {
            EventLogPosition result = writerWithPosition.readEventLogPositionAsync().get();
            assertEquals(position, result);
        }
    }

    @Test
    void shouldReturnNullPositionWhenPrimaryIsNotPositionReader() throws ExecutionException, InterruptedException {
        EventLogPosition result = fallbackWriter.readEventLogPositionAsync().get();
        assertNull(result);
    }

    @Test
    void shouldCloseAllResources() throws Exception {
        fallbackWriter.close();

        verify(replayService).close();
        verify(spillWriter).close();
        verify(primaryWriter).close();
    }

    @Test
    void shouldCloseOnlyOnceWhenClosedRepeatedly() throws Exception {
        fallbackWriter.close();
        fallbackWriter.close();

        // Моки считают вызовы, а не эффекты: без гарда каждый делегат получил бы close() дважды.
        verify(replayService, times(1)).close();
        verify(spillWriter, times(1)).close();
        verify(primaryWriter, times(1)).close();
    }

    @Test
    void shouldCloseAllResourcesEvenOnFailure() throws Exception {
        doThrow(new RuntimeException("replay close failed")).when(replayService).close();

        assertThrows(RuntimeException.class, () -> fallbackWriter.close());

        verify(spillWriter).close();
        verify(primaryWriter).close();
    }

    @Test
    void shouldReturnPrimaryWriter() {
        assertSame(primaryWriter, fallbackWriter.getPrimaryWriter());
    }

    @Test
    void shouldThrowOnNullArguments() {
        assertThrows(NullPointerException.class,
                () -> new FallbackEventLogWriter(null, spillWriter, replayService));
        assertThrows(NullPointerException.class,
                () -> new FallbackEventLogWriter(primaryWriter, null, replayService));
        assertThrows(NullPointerException.class,
                () -> new FallbackEventLogWriter(primaryWriter, spillWriter, null));
    }

    /**
     * Neither the primary write nor the spill took the batch: the decorator reports it as a terminal
     * failure and counts nothing — whether it is lost depends on the cursor, which only the exporter
     * sees (ADR-0012).
     */
    @Test
    void shouldReportTerminalFailureWithoutCountingWhenSpillFails() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        try (var writerWithMetrics = new FallbackEventLogWriter(
                primaryWriter, spillWriter, replayService, lostMetrics, "test", NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> items = TestDataGenerator.generateBatch(5);
            when(primaryWriter.writeEventLogDataAsync(items))
                    .thenReturn(CompletableFuture.failedFuture(
                            new RetryExhaustedException("All retries failed")));
            doThrow(new IOException("Disk full")).when(spillWriter).write(items);

            CompletableFuture<Void> result = writerWithMetrics.writeEventLogDataAsync(items);
            ExecutionException ex = assertThrows(ExecutionException.class, result::get);
            assertInstanceOf(RetryExhaustedException.class,
                    unwrapCompletionException(ex.getCause()));

            verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
        }
    }

    @Test
    void shouldReportTerminalFailureWithoutCountingWhenAsyncFailureAndSpillFails() throws Exception {
        ExportMetrics metrics = mock(ExportMetrics.class);
        try (var writerWithMetrics = new FallbackEventLogWriter(
                primaryWriter, spillWriter, replayService, metrics, "clickhouse", NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> items = TestDataGenerator.generateBatch(5);
            CompletableFuture<Void> failedFuture = new CompletableFuture<>();
            failedFuture.completeExceptionally(new RetryExhaustedException("Async retry failed"));

            when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(failedFuture);
            doThrow(new IOException("Disk full")).when(spillWriter).write(items);

            CompletableFuture<Void> result = writerWithMetrics.writeEventLogDataAsync(items);
            ExecutionException ex = assertThrows(ExecutionException.class, result::get);
            assertInstanceOf(RetryExhaustedException.class,
                    unwrapCompletionException(ex.getCause()));

            verify(spillWriter).write(items);
            verify(metrics, never()).recordLostItems(anyString(), anyInt());
        }
    }

    /**
     * Any exception the primary writer fails with is spilled, not only the storage's own types: a
     * batch the storage did not accept is lost only when the spill buffer does not accept it either
     * (issue #109 — ClickHouse surfaced its ordinary outage as a raw {@code SQLException} and lost it).
     */
    @Test
    @DisplayName("An unexpected exception from the primary is spilled, not counted lost")
    void shouldSpillAnUnexpectedExceptionFromThePrimary() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        var writerWithMetrics = writerWith(spillWriter, lostMetrics, CloseBudget.DEFAULTS);
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(
                CompletableFuture.failedFuture(new IllegalArgumentException("Bad data")));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> writerWithMetrics.writeEventLogDataAsync(items).get());

        Throwable thrown = unwrapCompletionException(ex.getCause());
        assertInstanceOf(SpilledToBufferException.class, thrown);
        assertInstanceOf(IllegalArgumentException.class, thrown.getCause());
        verify(spillWriter).write(items);
        verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
    }

    @Test
    @DisplayName("A raw SQLException from the primary is spilled, not counted lost")
    void shouldSpillARawSqlExceptionFromThePrimary() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        var writerWithMetrics = writerWith(spillWriter, lostMetrics, CloseBudget.DEFAULTS);
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(CompletableFuture.failedFuture(
                new CompletionException(new SQLException("Connection refused", "08006"))));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> writerWithMetrics.writeEventLogDataAsync(items).get());

        assertInstanceOf(SpilledToBufferException.class, unwrapCompletionException(ex.getCause()));
        verify(spillWriter).write(items);
        verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
    }

    @Test
    @DisplayName("An exception thrown synchronously by the primary is spilled, not counted lost")
    void shouldSpillAnExceptionThrownSynchronouslyByThePrimary() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        var writerWithMetrics = writerWith(spillWriter, lostMetrics, CloseBudget.DEFAULTS);
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        when(primaryWriter.writeEventLogDataAsync(items)).thenThrow(new NullPointerException("grouping"));

        assertThrows(SpilledToBufferException.class, () -> writerWithMetrics.writeEventLogDataAsync(items));

        verify(spillWriter).write(items);
        verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
    }

    /**
     * An {@link Error} is the one failure that is not spilled: the JVM itself is in trouble, and
     * writing the batch to disk from inside it is not something to rely on. It is surfaced as a
     * terminal {@link RetryExhaustedException} so the retry layer stops at once, and the exporter
     * accounts it.
     */
    @Test
    @DisplayName("An Error from the primary is reported terminal, not spilled")
    void shouldNotSpillAnErrorFromThePrimary() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        var writerWithMetrics = writerWith(spillWriter, lostMetrics, CloseBudget.DEFAULTS);
        List<EventLogItem> items = TestDataGenerator.generateBatch(3);
        when(primaryWriter.writeEventLogDataAsync(items))
                .thenReturn(CompletableFuture.failedFuture(new Error("simulated")));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> writerWithMetrics.writeEventLogDataAsync(items).get());

        Throwable thrown = unwrapCompletionException(ex.getCause());
        assertInstanceOf(RetryExhaustedException.class, thrown);
        assertInstanceOf(Error.class, thrown.getCause());
        verifyNoInteractions(spillWriter);
        verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
    }

    /**
     * Regression for the lost-items multi-count: a primary failure that is not spilled must stop the
     * real {@link ExponentialBackoffRetry} after one attempt.
     *
     * <p>Before the fix the non-spilled branch re-threw the original exception, which the
     * retry layer did not classify as terminal — so it retried up to {@code maxAttempts}, and
     * {@code recordLostItems}, counted here back then, fired once per attempt.
     */
    @Test
    void shouldAttemptOnceWhenDrivenThroughRealRetryLayer() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        try (var writerWithMetrics = new FallbackEventLogWriter(
                primaryWriter, spillWriter, replayService, lostMetrics, "test", NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> items = TestDataGenerator.generateBatch(4);
            when(primaryWriter.writeEventLogDataAsync(items))
                    .thenReturn(CompletableFuture.failedFuture(new Error("simulated")));

            var retry = new ExponentialBackoffRetry(3, 1L);

            assertThrows(RetryExhaustedException.class, () -> retry.execute(
                    () -> writerWithMetrics.writeEventLogDataAsync(items).get(),
                    () -> Thread.currentThread().isInterrupted()));

            // The batch is attempted exactly once — no retry-driven multi-count — and the exporter,
            // not the decorator, accounts it.
            verify(primaryWriter, times(1)).writeEventLogDataAsync(items);
            verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
            verifyNoInteractions(spillWriter);
        }
    }

    /**
     * Regression for the silent drop (issue #37), <b>path B</b>: the writer thread is still inside
     * {@code writeBatch} while the decorator is already closed, so the exporter classifies the batch
     * {@code LOST} and confirms the watermark — the data is gone for good.
     *
     * <p>{@code DiskSpillWriter.write} rejects a write after {@code close()} with an
     * {@link IllegalStateException}, which is a {@code RuntimeException} and used to escape
     * {@code trySpillToDisk} as a failure the retry layer took for retryable. Neither
     * {@code events.lost} nor {@code events.discarded} moved, because {@code classifyFailure} trusted
     * this class to have counted. Since #126 the exporter counts every such batch itself; what stays
     * this class's job is to report it as terminal.
     */
    @Test
    @DisplayName("A write to an already closed spill buffer is reported terminal, not swallowed")
    void shouldReportTerminalFailureWhenSpillBufferIsAlreadyClosed() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        try (var writerWithMetrics = new FallbackEventLogWriter(
                primaryWriter, spillWriter, replayService, lostMetrics, "test", NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> items = TestDataGenerator.generateBatch(5);
            when(primaryWriter.writeEventLogDataAsync(items))
                    .thenReturn(CompletableFuture.failedFuture(
                            new RetryExhaustedException("All retries failed")));
            doThrow(new SpillClosedException("test")).when(spillWriter).write(items);

            CompletableFuture<Void> result = writerWithMetrics.writeEventLogDataAsync(items);
            ExecutionException ex = assertThrows(ExecutionException.class, result::get);
            // Terminal, so the retry layer stops immediately instead of replaying the same failure.
            assertInstanceOf(RetryExhaustedException.class, unwrapCompletionException(ex.getCause()));

            verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
        }
    }

    /**
     * The same defect driven through the real retry layer: before the fix the escaping
     * {@link IllegalStateException} was not recognised by {@code ExponentialBackoffRetry
     * .isNonRetryable}, so the batch was replayed {@code maxAttempts} times with backoff — a retry
     * storm during shutdown, of all moments.
     */
    @Test
    @DisplayName("A closed spill buffer does not trigger a retry storm")
    void shouldNotRetryWhenSpillBufferIsAlreadyClosed() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        try (var writerWithMetrics = new FallbackEventLogWriter(
                primaryWriter, spillWriter, replayService, lostMetrics, "test", NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> items = TestDataGenerator.generateBatch(4);
            when(primaryWriter.writeEventLogDataAsync(items))
                    .thenReturn(CompletableFuture.failedFuture(
                            new RetryExhaustedException("All retries failed")));
            doThrow(new SpillClosedException("test")).when(spillWriter).write(items);

            var retry = new ExponentialBackoffRetry(3, 1L);

            assertThrows(RetryExhaustedException.class, () -> retry.execute(
                    () -> writerWithMetrics.writeEventLogDataAsync(items).get(),
                    () -> Thread.currentThread().isInterrupted()));

            verify(primaryWriter, times(1)).writeEventLogDataAsync(items);
            verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
        }
    }

    /**
     * The narrow {@link SpillClosedException} must not become a catch-all for its supertype: an
     * {@link IllegalStateException} from anywhere else inside {@code write} has to land in the
     * residual branch, which logs it with a stack trace instead of asserting a cause it does not
     * know. The outcome is the same either way — what differs is whether the log tells the truth.
     */
    @Test
    @DisplayName("An unrelated IllegalStateException is reported terminal without being blamed on close()")
    void shouldReportUnrelatedIllegalStateAsTerminal() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        try (var writerWithMetrics = new FallbackEventLogWriter(
                primaryWriter, spillWriter, replayService, lostMetrics, "test", NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> items = TestDataGenerator.generateBatch(3);
            when(primaryWriter.writeEventLogDataAsync(items))
                    .thenReturn(CompletableFuture.failedFuture(
                            new RetryExhaustedException("All retries failed")));
            doThrow(new IllegalStateException("meter registry is closed"))
                    .when(spillWriter).write(items);

            CompletableFuture<Void> result = writerWithMetrics.writeEventLogDataAsync(items);
            ExecutionException ex = assertThrows(ExecutionException.class, result::get);
            assertInstanceOf(RetryExhaustedException.class, unwrapCompletionException(ex.getCause()));

            verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
        }
    }

    /**
     * Issue #38, the case that used to be issue #37's <b>path A</b>: a write abandoned on the
     * forced-shutdown deadline settles after {@code close()} began, and its {@code exceptionally}
     * stage must still find an open spill buffer.
     *
     * <p>This test replaces {@code shouldRecordLostItemsWhenFutureFailsAfterClose}, which asserted the
     * opposite — that the batch was <em>accounted lost</em>. Accounting the loss was the whole of the
     * #37 fix and was correct while the buffer died first; #38 makes the batch survive instead, so the
     * assertion inverts: spilled, and no loss recorded at all.
     *
     * <p>Deterministic without threads or sleeps: {@code primaryWriter.close()} settles the future, so
     * the dependent stage runs on this very thread, inside {@code close()}, between the primary being
     * closed and the buffer being armed. The spill writer is real rather than mocked — only then does
     * {@code close()} actually arm the rejection, so the test exercises the chain instead of its stub.
     */
    @Test
    @Timeout(15)
    @DisplayName("A write settling while close() runs is spilled, not lost")
    void closeClosesPrimaryBeforeSpillSoALateFailureStillSpills() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        var realSpillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, "test", null);
        var writerWithMetrics = writerWith(realSpillWriter, lostMetrics, CloseBudget.DEFAULTS);

        List<EventLogItem> items = TestDataGenerator.generateBatch(6);
        CompletableFuture<Void> inFlight = new CompletableFuture<>();
        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(inFlight);
        doAnswer(_ -> {
            inFlight.completeExceptionally(new StorageException("settled as the pool went down"));
            return null;
        }).when(primaryWriter).close();

        CompletableFuture<Void> result = writerWithMetrics.writeEventLogDataAsync(items);
        writerWithMetrics.close();

        ExecutionException ex = assertThrows(ExecutionException.class, result::get);
        assertInstanceOf(SpilledToBufferException.class, unwrapCompletionException(ex.getCause()));
        assertEquals(1, realSpillWriter.getPendingFileCount(), "the batch must be on disk");
        verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
    }

    /**
     * The drain proper: the future settles on another thread <em>after</em> the delegates are closed,
     * so only an explicit wait can keep the buffer open for it. Without the wait {@code close()} would
     * return in well under a millisecond and the batch would hit a closed buffer.
     */
    @Test
    @Timeout(30)
    @DisplayName("close() waits for an in-flight write to reach the spill buffer")
    void closeWaitsForAnInFlightWriteToReachTheSpillBuffer() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        var realSpillWriter = new DiskSpillWriter(tempDir.resolve("spill"), 100, "test", null);
        var writerWithMetrics = writerWith(realSpillWriter, lostMetrics, new CloseBudget(10_000L, 35_000L));

        List<EventLogItem> items = TestDataGenerator.generateBatch(4);
        CompletableFuture<Void> inFlight = new CompletableFuture<>();
        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(inFlight);

        CompletableFuture<Void> result = writerWithMetrics.writeEventLogDataAsync(items);
        Thread settler = Thread.ofVirtual().start(() -> {
            sleepQuietly(300);
            inFlight.completeExceptionally(new StorageException("late but spillable"));
        });

        long startNanos = System.nanoTime();
        writerWithMetrics.close();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        settler.join();

        assertTrue(elapsedMs >= 250, "close() must have waited for the write, took " + elapsedMs + "ms");
        assertInstanceOf(SpilledToBufferException.class,
                unwrapCompletionException(assertThrows(ExecutionException.class, result::get).getCause()));
        assertEquals(1, realSpillWriter.getPendingFileCount());
        verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
    }

    /**
     * A backend that never answers must not hold the shutdown open: the wait is bounded, and the
     * {@code @Timeout} is what catches an unbounded {@code await()} slipping in.
     */
    @Test
    @Timeout(15)
    @DisplayName("The drain gives up when its own budget expires")
    void closeGivesUpOnTheDrainBudget() throws Exception {
        var writerWithBudget = writerWith(spillWriter, null, new CloseBudget(300L, 35_000L));
        neverSettlingWrite(writerWithBudget);

        long elapsedMs = timeClose(writerWithBudget);

        assertTrue(elapsedMs >= 250, "the drain must have used its budget, took " + elapsedMs + "ms");
        assertTrue(elapsedMs < 5_000, "the drain must not outlive its budget, took " + elapsedMs + "ms");
    }

    @Test
    @Timeout(15)
    @DisplayName("A zero drain timeout disables the wait entirely")
    void closeWithZeroDrainDoesNotWait() throws Exception {
        var writerWithBudget = writerWith(spillWriter, null, new CloseBudget(0L, 35_000L));
        neverSettlingWrite(writerWithBudget);

        assertTrue(timeClose(writerWithBudget) < 500, "a zero budget must not wait at all");
    }

    /**
     * Coarse guard: the drain must be bounded by the close budget rather than by its own generous
     * timeout. It separates "capped somehow" from "not capped at all" — it deliberately does not try
     * to separate the remainder from a static share of the budget, because at any budget small enough
     * to keep the test fast the two differ by a few hundred milliseconds, which is noise on a loaded
     * CI. That distinction is pinned exactly, and without timing, by
     * {@link #drainIsSkippedWhenTheCloseBudgetIsAlreadySpent}.
     */
    @Test
    @Timeout(30)
    @DisplayName("The drain is bounded by the close budget, not by its own timeout")
    void drainIsCappedByTheRemainingCloseBudget() throws Exception {
        var writerWithBudget = writerWith(spillWriter, null, new CloseBudget(20_000L, 1_000L));
        doAnswer(_ -> {
            sleepQuietly(600);
            return null;
        }).when(replayService).close();
        neverSettlingWrite(writerWithBudget);

        long elapsedMs = timeClose(writerWithBudget);

        assertTrue(elapsedMs < 10_000,
                "the drain must live inside the close budget, close() took " + elapsedMs + "ms");
    }

    /**
     * The exact discriminator between "remainder of the budget" and "static share of the budget".
     *
     * <p>The replay service alone outlives the whole budget, so a drain computed as a remainder gets a
     * non-positive ceiling and is skipped outright; a drain computed as a share would still run its
     * share and then expire. Both arm the buffer over a live write and so move the same counter — what
     * differs is which of the two WARNs is emitted, and that is what the assertion reads. No sleep
     * tuning, no CI-load sensitivity.
     */
    @Test
    @Timeout(30)
    @DisplayName("An already-spent close budget skips the drain entirely")
    void drainIsSkippedWhenTheCloseBudgetIsAlreadySpent() throws Exception {
        Logger drainLogger = mock(Logger.class);
        ExportMetrics drainMetrics = mock(ExportMetrics.class);
        var writerWithBudget = new FallbackEventLogWriter(primaryWriter, spillWriter, replayService,
                drainMetrics, "test", drainLogger, new CloseBudget(10_000L, 300L));
        doAnswer(_ -> {
            sleepQuietly(500);
            return null;
        }).when(replayService).close();
        neverSettlingWrite(writerWithBudget);

        long elapsedMs = timeClose(writerWithBudget);

        verify(drainLogger).warn(contains("Skipping the in-flight drain"),
                any(), any(), any(), any());
        verify(drainLogger, never()).warn(contains("Closing the spill buffer"),
                any(), any(), any(), any());
        // The consequence is the same either way, so the counter cannot tell the two apart.
        verify(drainMetrics, times(1)).recordSpillDrainTimeout("test");
        assertTrue(elapsedMs < 3_000,
                "an exhausted budget must skip the drain, close() took " + elapsedMs + "ms");
    }

    /**
     * A stop where the budget ran out but no write was outstanding is healthy — a slow
     * {@code SpillReplayService.close()} and nothing at risk. Warning about it would train operators to
     * scroll past the line that does matter, so this path is silent and moves no counter.
     */
    @Test
    @Timeout(30)
    @DisplayName("A skipped drain with nothing in flight is silent")
    void skippedDrainWithNothingInFlightIsSilent() throws Exception {
        Logger drainLogger = mock(Logger.class);
        ExportMetrics drainMetrics = mock(ExportMetrics.class);
        var writerWithBudget = new FallbackEventLogWriter(primaryWriter, spillWriter, replayService,
                drainMetrics, "test", drainLogger, new CloseBudget(10_000L, 300L));
        doAnswer(_ -> {
            sleepQuietly(500);
            return null;
        }).when(replayService).close();

        writerWithBudget.close();

        verify(drainMetrics, never()).recordSpillDrainTimeout(anyString());
        verify(drainLogger, never()).warn(contains("Skipping the in-flight drain"),
                any(), any(), any(), any());
    }

    /**
     * The manager interrupts the session thread once its own budget runs out. The drain must yield to
     * that immediately, restore the flag for whoever asked, and still arm the buffer.
     */
    @Test
    @Timeout(15)
    @DisplayName("An interrupted drain yields at once, keeps the flag and still closes the spill buffer")
    void closeDrainYieldsToInterruptAndStillClosesSpill() throws Exception {
        var writerWithBudget = writerWith(spillWriter, null, new CloseBudget(30_000L, 35_000L));
        neverSettlingWrite(writerWithBudget);

        boolean stillInterrupted;
        long elapsedMs;
        try {
            Thread.currentThread().interrupt();
            elapsedMs = timeClose(writerWithBudget);
            stillInterrupted = Thread.currentThread().isInterrupted();
        } finally {
            // JUnit reuses this thread: a leaked flag would fail the next test for an unrelated reason.
            Thread.interrupted();
        }

        assertTrue(elapsedMs < 5_000, "an interrupt must cut the drain short, took " + elapsedMs + "ms");
        assertTrue(stillInterrupted, "the interrupt flag must survive close()");
        verify(spillWriter).close();
    }

    @Test
    @DisplayName("close() closes the replay service, then the primary writer, then the spill buffer")
    void closeOrdersReplayThenPrimaryThenSpill() throws Exception {
        fallbackWriter.close();

        InOrder inOrder = inOrder(replayService, primaryWriter, spillWriter);
        inOrder.verify(replayService).close();
        inOrder.verify(primaryWriter).close();
        inOrder.verify(spillWriter).close();
    }

    @Test
    @Timeout(15)
    @DisplayName("A write that failed synchronously does not keep the drain waiting")
    void closeDoesNotWaitAfterASynchronousSpill() throws Exception {
        var writerWithBudget = writerWith(spillWriter, null, new CloseBudget(5_000L, 35_000L));
        List<EventLogItem> items = TestDataGenerator.generateBatch(3);
        when(primaryWriter.writeEventLogDataAsync(items))
                .thenThrow(new StorageException("backend refused on the spot"));

        assertThrows(SpilledToBufferException.class, () -> writerWithBudget.writeEventLogDataAsync(items));

        assertTrue(timeClose(writerWithBudget) < 500, "the counter must not leak on the synchronous path");
    }

    @Test
    @Timeout(15)
    @DisplayName("Successful writes do not keep the drain waiting")
    void closeDoesNotWaitAfterSuccessfulWrites() throws Exception {
        var writerWithBudget = writerWith(spillWriter, null, new CloseBudget(5_000L, 35_000L));
        when(primaryWriter.writeEventLogDataAsync(anyList()))
                .thenReturn(CompletableFuture.completedFuture(null));
        for (int i = 0; i < 3; i++) {
            writerWithBudget.writeEventLogDataAsync(TestDataGenerator.generateBatch(2)).get();
        }

        assertTrue(timeClose(writerWithBudget) < 500, "successful writes must decrement the counter too");
    }

    /**
     * A submit that loses the race with the executor's shutdown surfaces as
     * {@link RejectedExecutionException} rather than a {@code StorageException}, and must still spill.
     */
    @Test
    @DisplayName("A rejected submit is spilled, not counted lost")
    void shouldSpillWhenPrimaryRejectsExecution() {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        var writerWithMetrics = writerWith(spillWriter, lostMetrics, CloseBudget.DEFAULTS);
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(
                CompletableFuture.failedFuture(new RejectedExecutionException("pool shut down")));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> writerWithMetrics.writeEventLogDataAsync(items).get());

        assertInstanceOf(SpilledToBufferException.class, unwrapCompletionException(ex.getCause()));
        verify(lostMetrics, never()).recordLostItems(anyString(), anyInt());
    }

    @Test
    @Timeout(15)
    @DisplayName("A drain that runs out of budget is visible as a metric, not only a log line")
    void drainTimeoutIsRecordedAsAMetric() throws Exception {
        ExportMetrics drainMetrics = mock(ExportMetrics.class);
        var writerWithMetrics = writerWith(spillWriter, drainMetrics, new CloseBudget(200L, 35_000L));
        neverSettlingWrite(writerWithMetrics);

        writerWithMetrics.close();

        verify(drainMetrics, times(1)).recordSpillDrainTimeout("test");
    }

    @Test
    @DisplayName("Spill WARN logs the deepest cause with its own message, not just the retry wrapper (#130)")
    void spillWarnLogsDeepestStorageFailureCause() throws Exception {
        Logger warnLogger = mock(Logger.class);
        var writerWithLogger = new FallbackEventLogWriter(primaryWriter, spillWriter, replayService,
                null, "test", warnLogger, CloseBudget.DEFAULTS);
        List<EventLogItem> items = TestDataGenerator.generateBatch(3);
        Path spillPath = Path.of("/tmp/spill-1-1.jsonl");
        when(spillWriter.write(items)).thenReturn(spillPath);
        Throwable root = new StorageException("Failed to connect to any of 2 ElasticSearch nodes.");
        Throwable outer = new StorageException("Max retries reached for write operation", root);
        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(CompletableFuture.failedFuture(outer));

        ExecutionException ex = assertThrows(ExecutionException.class,
                () -> writerWithLogger.writeEventLogDataAsync(items).get());
        assertInstanceOf(SpilledToBufferException.class, unwrapCompletionException(ex.getCause()));

        verify(warnLogger).warn("Spilled {} items to disk due to storage failure: {}",
                3, "StorageException: Failed to connect to any of 2 ElasticSearch nodes.");
    }

    private FallbackEventLogWriter writerWith(DiskSpillWriter spill, @Nullable ExportMetrics exportMetrics,
                                              CloseBudget budget) {
        return new FallbackEventLogWriter(primaryWriter, spill, replayService, exportMetrics, "test",
                NOPLogger.NOP_LOGGER, budget);
    }

    /** Hands the writer a batch whose future never settles, so only the budget can end the drain. */
    private void neverSettlingWrite(FallbackEventLogWriter writer) {
        List<EventLogItem> items = TestDataGenerator.generateBatch(3);
        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(new CompletableFuture<>());
        writer.writeEventLogDataAsync(items);
    }

    private static long timeClose(FallbackEventLogWriter writer) throws Exception {
        long startNanos = System.nanoTime();
        writer.close();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private static void sleepQuietly(long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static Throwable unwrapCompletionException(Throwable t) {
        return t instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : t;
    }
}
