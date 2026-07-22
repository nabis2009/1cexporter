package com.onec.log.exporter.retry;

import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.spill.SpilledToBufferException;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ExponentialBackoffRetryTest {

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
    void shouldStopWhenThreadIsInterrupted() {
        var retry = new ExponentialBackoffRetry(5, 10, logger);

        Thread.currentThread().interrupt();

        assertThrows(RetryExhaustedException.class, () ->
            retry.execute(() -> {
                throw new RuntimeException("Should not retry when interrupted");
            }, () -> false)
        );

        assertTrue(Thread.currentThread().isInterrupted());
        Thread.interrupted();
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
                throw new SpilledToBufferException(5, new RuntimeException("storage down"));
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
                throw new ExecutionException(new SpilledToBufferException(5, new RuntimeException("down")));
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
                        new CompletionException(new SpilledToBufferException(5, new RuntimeException("down"))));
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
