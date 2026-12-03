package com.onec.log.exporter.retry;

import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.spill.SpilledToBufferException;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ExponentialBackoffRetryTest {

    /** Stand-in for the file a real spill always carries; irrelevant to these tests, but the
     * constructor requires it to be stated rather than defaulted. */
    private static final Path SPILL_FILE = Path.of("spill-test.jsonl");

    private static final Logger logger = LoggerFactory.getLogger(ExponentialBackoffRetryTest.class);

    @Test
    void shouldSucceedOnFirstAttempt() throws InterruptedException {
        var retry = new ExponentialBackoffRetry(3, 100, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        String result = retry.execute(() -> {
            attempts.incrementAndGet();
            return "success";
        }, () -> false);

        assertEquals("success", result);
        assertEquals(1, attempts.get());
    }

    @Test
    void shouldRetryOnFailureAndSucceed() throws InterruptedException {
        var retry = new ExponentialBackoffRetry(3, 50, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        String result = retry.execute(() -> {
            if (attempts.incrementAndGet() < 2) {
                throw new RuntimeException("Transient failure");
            }
            return "success";
        }, () -> false);

        assertEquals("success", result);
        assertEquals(2, attempts.get());
    }

    @Test
    void shouldThrowRetryExhaustedExceptionAfterMaxAttempts() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                throw new RuntimeException("Always fails");
            }, () -> false)
        );

        assertEquals(3, attempts.get());
    }

    @Test
    void shouldStopWhenCancelled() {
        var retry = new ExponentialBackoffRetry(5, 50, logger);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicInteger attempts = new AtomicInteger(0);

        assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                if (attempts.incrementAndGet() >= 2) {
                    cancelled.set(true);
                }
                throw new RuntimeException("Fails");
            }, cancelled::get)
        );

        assertEquals(2, attempts.get());
    }

    @Test
    void shouldHandleExecutionException() throws InterruptedException {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        String result = retry.execute(() -> {
            if (attempts.incrementAndGet() < 2) {
                throw new ExecutionException("Wrapped", new RuntimeException("Cause"));
            }
            return "success";
        }, () -> false);

        assertEquals("success", result);
        assertEquals(2, attempts.get());
    }

    @Test
    void shouldRethrowInterruptedException() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);

        assertThrows(InterruptedException.class, () ->
            retry.execute(() -> {
                throw new InterruptedException("Interrupted");
            }, () -> false)
        );
    }

    @Test
    void shouldThrowInterruptedExceptionWhenThreadIsAlreadyInterrupted() {
        var retry = new ExponentialBackoffRetry(5, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        Thread.currentThread().interrupt();

        assertThrows(InterruptedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                return "unreachable";
            }, () -> Thread.currentThread().isInterrupted())
        );

        assertEquals(0, attempts.get());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void shouldThrowInterruptedExceptionWhenInterruptedBetweenAttempts() {
        var retry = new ExponentialBackoffRetry(3, 50, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        assertThrows(InterruptedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                Thread.currentThread().interrupt();
                throw new RuntimeException("Transient failure");
            }, () -> Thread.currentThread().isInterrupted())
        );

        assertEquals(1, attempts.get());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void shouldThrowRetryExhaustedWhenLastAttemptFailsEvenIfInterrupted() {
        var retry = new ExponentialBackoffRetry(1, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);
        try {
            var ex = assertThrows(RetryExhaustedException.class, () ->
                retry.execute(() -> {
                    attempts.incrementAndGet();
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Terminal failure");
                }, () -> false)
            );

            assertEquals(1, attempts.get());
            assertEquals("Terminal failure", ex.getCause().getMessage());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void shouldRejectInvalidMaxAttempts() {
        assertThrows(IllegalArgumentException.class, () ->
            new ExponentialBackoffRetry(0, 100, logger)
        );

        assertThrows(IllegalArgumentException.class, () ->
            new ExponentialBackoffRetry(-1, 100, logger)
        );
    }

    @Test
    void shouldRejectInvalidBaseDelay() {
        assertThrows(IllegalArgumentException.class, () ->
            new ExponentialBackoffRetry(3, 0, logger)
        );

        assertThrows(IllegalArgumentException.class, () ->
            new ExponentialBackoffRetry(3, -100, logger)
        );
    }

    @Test
    void shouldRejectNullLogger() {
        assertThrows(NullPointerException.class, () ->
            new ExponentialBackoffRetry(3, 100, null)
        );
    }

    @Test
    void shouldRejectNullAction() {
        var retry = new ExponentialBackoffRetry(3, 100, logger);
        assertThrows(NullPointerException.class, () ->
            retry.execute((Callable<String>) null, () -> false)
        );
    }

    @Test
    void shouldRejectNullShouldCancel() {
        var retry = new ExponentialBackoffRetry(3, 100, logger);
        assertThrows(NullPointerException.class, () ->
            retry.execute(() -> "ok", null)
        );
    }

    @Test
    void shouldExecuteRunnableVariant() throws InterruptedException {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicBoolean executed = new AtomicBoolean(false);

        retry.execute(() -> executed.set(true), () -> false);

        assertTrue(executed.get());
    }

    @Test
    void gettersShouldReturnConfiguredValues() {
        var retry = new ExponentialBackoffRetry(5, 200, logger);

        assertEquals(5, retry.getMaxAttempts());
        assertEquals(200, retry.getBaseDelayMs());
    }

    @Test
    void shouldNotRetrySpilledToBufferException() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        var ex = assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                throw new SpilledToBufferException(5, new RuntimeException("storage down"), SPILL_FILE);
            }, () -> false)
        );

        assertEquals(1, attempts.get());
        assertInstanceOf(SpilledToBufferException.class, ex.getCause());
    }

    @Test
    void shouldNotRetryCircuitBreakerOpenException() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        var ex = assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                throw new CircuitBreakerOpenException("test", Duration.ofSeconds(30));
            }, () -> false)
        );

        assertEquals(1, attempts.get());
        assertInstanceOf(CircuitBreakerOpenException.class, ex.getCause());
    }

    @Test
    void shouldNotRetrySpilledToBufferExceptionWrappedInExecutionException() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        var ex = assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                throw new ExecutionException(new SpilledToBufferException(5, new RuntimeException("down"), SPILL_FILE));
            }, () -> false)
        );

        assertEquals(1, attempts.get());
        assertInstanceOf(SpilledToBufferException.class, ex.getCause().getCause());
    }

    @Test
    void shouldNotRetrySpilledToBufferExceptionWrappedInCompletionException() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                throw new ExecutionException(
                        new CompletionException(new SpilledToBufferException(5, new RuntimeException("down"), SPILL_FILE)));
            }, () -> false)
        );

        assertEquals(1, attempts.get());
    }

    /**
     * An {@link Error} a failed future reports is not repeated (ADR-0013). Before #134 the
     * {@code ExecutionException} around it was an ordinary failure, retried {@code maxAttempts} times.
     */
    @Test
    void shouldNotRetryErrorReportedByAFailedFuture() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);
        var error = new NoClassDefFoundError("Could not initialize class org.xerial.snappy.Snappy");

        var thrown = assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                return CompletableFuture.failedFuture(error).get();
            }, () -> false)
        );

        assertEquals(1, attempts.get());
        assertSame(error, thrown.getCause().getCause(), "the Error stays in the chain for the caller");
    }

    /**
     * An {@link Error} a storage wrapped in an exception of its own is that storage's failure, not one
     * the action reports, and is retried like any other (#129) — the exporter does not fail the session
     * on it either, since both ask {@link RetryStrategy#reportedError}.
     */
    @Test
    void shouldRetryAnErrorAStorageWrappedInItsOwnException() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);
        var wrapped = new StorageException("Failed to send payload after 3 retries",
                new NoClassDefFoundError("Could not initialize class org.xerial.snappy.Snappy"));

        assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                return CompletableFuture.failedFuture(wrapped).get();
            }, () -> false)
        );

        assertEquals(3, attempts.get());
    }

    /** One the action throws itself is not caught at all, let alone repeated. */
    @Test
    void shouldPassThroughErrorThrownByTheAction() {
        var retry = new ExponentialBackoffRetry(3, 10, logger);
        AtomicInteger attempts = new AtomicInteger(0);

        assertThrows(StackOverflowError.class, () ->
            retry.execute(() -> {
                attempts.incrementAndGet();
                throw new StackOverflowError();
            }, () -> false)
        );

        assertEquals(1, attempts.get());
    }

    @Test
    void calculateDelayIsCappedAndNeverNegativeForLargeAttempts() throws Exception {
        // Without the cap, baseDelayMs * (1L << (attempt-1)) overflows to a negative value at high
        // attempt counts, and Thread.sleep(negative) throws IllegalArgumentException.
        var retry = new ExponentialBackoffRetry(200, 1000, logger);
        var method = ExponentialBackoffRetry.class.getDeclaredMethod("calculateDelay", int.class);
        method.setAccessible(true);

        for (int attempt : new int[]{1, 5, 20, 40, 63, 64, 100, 200}) {
            long delay = (Long) method.invoke(retry, attempt);
            assertTrue(delay >= 0, "delay must never be negative (attempt=" + attempt + ", got " + delay + ")");
            assertTrue(delay <= 30_000L, "delay must be capped at 30s (attempt=" + attempt + ", got " + delay + ")");
        }
    }
}
