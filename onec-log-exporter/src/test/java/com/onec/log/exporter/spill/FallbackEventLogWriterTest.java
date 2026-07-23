package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FallbackEventLogWriterTest {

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

    @Test
    void shouldRecordLostItemsAndThrowWhenSpillFails() throws Exception {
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

            verify(lostMetrics).recordLostItems("test", 5);
        }
    }

    @Test
    void shouldRecordLostItemsAndThrowWhenAsyncFailureAndSpillFails() throws Exception {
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
            verify(metrics).recordLostItems("clickhouse", 5);
        }
    }

    @Test
    void shouldNotSpillOnNonRetriableError() {
        List<EventLogItem> items = TestDataGenerator.generateBatch(5);
        CompletableFuture<Void> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new IllegalArgumentException("Bad data"));

        when(primaryWriter.writeEventLogDataAsync(items)).thenReturn(failedFuture);

        CompletableFuture<Void> result = fallbackWriter.writeEventLogDataAsync(items);

        ExecutionException ex = assertThrows(ExecutionException.class, result::get);
        // Non-retriable failures are surfaced as a terminal RetryExhaustedException
        // (so the retry layer stops immediately); the original cause is preserved.
        Throwable thrown = unwrapCompletionException(ex.getCause());
        assertInstanceOf(RetryExhaustedException.class, thrown);
        assertInstanceOf(IllegalArgumentException.class, thrown.getCause());
        verifyNoInteractions(spillWriter);
    }

    @Test
    void shouldRecordLostItemsOnNonRetriableError() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        try (var writerWithMetrics = new FallbackEventLogWriter(
                primaryWriter, spillWriter, replayService, lostMetrics, "test", NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> items = TestDataGenerator.generateBatch(3);
            when(primaryWriter.writeEventLogDataAsync(items))
                    .thenReturn(CompletableFuture.failedFuture(
                            new IllegalArgumentException("Bad data")));

            CompletableFuture<Void> result = writerWithMetrics.writeEventLogDataAsync(items);
            ExecutionException ex = assertThrows(ExecutionException.class, result::get);
            Throwable thrown = unwrapCompletionException(ex.getCause());
            assertInstanceOf(RetryExhaustedException.class, thrown);
            assertInstanceOf(IllegalArgumentException.class, thrown.getCause());

            verifyNoInteractions(spillWriter);
            verify(lostMetrics).recordLostItems("test", 3);
        }
    }

    /**
     * Regression for the lost-items multi-count: a non-retriable primary failure must be
     * accounted exactly once even when driven through the real {@link ExponentialBackoffRetry}.
     *
     * <p>Before the fix the non-retriable branch re-threw the original exception, which the
     * retry layer did not classify as terminal — so it retried up to {@code maxAttempts} and
     * {@code recordLostItems} fired once per attempt.
     */
    @Test
    void shouldRecordLostItemsOnceWhenDrivenThroughRealRetryLayer() throws Exception {
        ExportMetrics lostMetrics = mock(ExportMetrics.class);
        try (var writerWithMetrics = new FallbackEventLogWriter(
                primaryWriter, spillWriter, replayService, lostMetrics, "test", NOPLogger.NOP_LOGGER)) {

            List<EventLogItem> items = TestDataGenerator.generateBatch(4);
            when(primaryWriter.writeEventLogDataAsync(items))
                    .thenReturn(CompletableFuture.failedFuture(
                            new IllegalArgumentException("Bad data")));

            var retry = new ExponentialBackoffRetry(3, 1L);

            assertThrows(RetryExhaustedException.class, () -> retry.execute(
                    () -> writerWithMetrics.writeEventLogDataAsync(items).get(),
                    () -> Thread.currentThread().isInterrupted()));

            // The batch is attempted (and accounted) exactly once — no retry-driven multi-count.
            verify(primaryWriter, times(1)).writeEventLogDataAsync(items);
            verify(lostMetrics, times(1)).recordLostItems("test", 4);
            verifyNoInteractions(spillWriter);
        }
    }

    private static Throwable unwrapCompletionException(Throwable t) {
        return t instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : t;
    }
}
