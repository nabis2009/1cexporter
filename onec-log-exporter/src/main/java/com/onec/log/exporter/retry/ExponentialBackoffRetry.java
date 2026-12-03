package com.onec.log.exporter.retry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.spill.SpilledToBufferException;
import com.onec.log.exporter.util.ExceptionUtils;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;

public final class ExponentialBackoffRetry implements RetryStrategy {

    private static final Logger DEFAULT_LOGGER = LoggerFactory.getLogger(ExponentialBackoffRetry.class);

    /**
     * Upper bound on a single backoff so a large attempt count cannot overflow the {@code 1L << n}
     * shift into a negative delay ({@code Thread.sleep} then throws {@link IllegalArgumentException}).
     * Mirrors the cap in {@code StorageUtils.calculateBackoffDelay}
     * ({@code AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC} = 30s).
     */
    private static final long MAX_DELAY_MS = 30_000L;

    private final int maxAttempts;
    private final long baseDelayMs;
    private final Logger logger;

    public ExponentialBackoffRetry(int maxAttempts, long baseDelayMs) {
        this(maxAttempts, baseDelayMs, DEFAULT_LOGGER);
    }

    public ExponentialBackoffRetry(int maxAttempts, long baseDelayMs, Logger logger) {
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be > 0");
        }
        if (baseDelayMs <= 0) {
            throw new IllegalArgumentException("baseDelayMs must be > 0");
        }
        this.maxAttempts = maxAttempts;
        this.baseDelayMs = baseDelayMs;
        this.logger = Objects.requireNonNull(logger, "logger must not be null");
    }

    @Override
    public <T> T execute(Callable<T> action, BooleanSupplier shouldCancel) throws InterruptedException {
        Objects.requireNonNull(action, "action must not be null");
        Objects.requireNonNull(shouldCancel, "shouldCancel must not be null");

        int attempt = 0;
        Exception lastException = null;

        while (attempt < maxAttempts) {
            if (Thread.interrupted()) {
                throw new InterruptedException("Retry interrupted before attempt " + (attempt + 1));
            }
            if (shouldCancel.getAsBoolean()) {
                break;
            }
            try {
                return action.call();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                if (isNonRetryable(e)) {
                    throw new RetryExhaustedException(
                            "Operation failed with non-retryable exception", e);
                }
                lastException = e;
                attempt++;
                if (attempt < maxAttempts) {
                    if (Thread.interrupted()) {
                        throw new InterruptedException("Retry interrupted after attempt " + attempt);
                    }
                    if (shouldCancel.getAsBoolean()) {
                        break;
                    }
                    waitBeforeRetry(attempt, e);
                }
            }
        }

        throw new RetryExhaustedException(
                String.format("Operation failed after %d attempts", maxAttempts),
                lastException
        );
    }

    private void waitBeforeRetry(int attempt, Exception e) throws InterruptedException {
        long delay = calculateDelay(attempt);
        if (logger.isWarnEnabled()) {
            logger.warn("Operation failed (attempt {}/{}), retrying in {}ms: {}",
                    attempt, maxAttempts, delay, extractMessage(e));
        }
        Thread.sleep(delay);
    }

    private long calculateDelay(int attempt) {
        int shift = Math.min(attempt - 1, 30);            // bound the shift so 1L << shift cannot overflow
        long raw = baseDelayMs << shift;
        long capped = (raw < 0 || raw > MAX_DELAY_MS) ? MAX_DELAY_MS : raw; // raw < 0 also catches overflow
        // Shared equal-jitter helper so this layer and the bulk retry layer stay in sync.
        return com.onec.log.exporter.util.StorageUtils.applyJitter(capped);
    }

    private String extractMessage(Exception e) {
        if (e instanceof ExecutionException && e.getCause() != null) {
            return e.getCause().getMessage();
        }
        return e.getMessage();
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public long getBaseDelayMs() {
        return baseDelayMs;
    }

    /**
     * An {@link Error} a failed future reports is not repeated: an {@code ExecutionException} is an
     * {@code Exception}, and without this check the retries would rerun a broken JVM or broken code
     * {@code maxAttempts} times (ADR-0013). One the action throws itself is not caught at all. What
     * counts as reported is {@link RetryStrategy#reportedError}'s call, shared with the exporter.
     */
    private static boolean isNonRetryable(Exception e) {
        Throwable cause = ExceptionUtils.unwrapCompletion(e);
        return cause instanceof CircuitBreakerOpenException
                || cause instanceof RetryExhaustedException
                || cause instanceof SpilledToBufferException
                || RetryStrategy.reportedError(e) != null;
    }
}
