package com.onec.log.exporter.retry;

import com.onec.log.exporter.util.ExceptionUtils;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;

@FunctionalInterface
public interface RetryStrategy {

    /**
     * Runs {@code action}, repeating it on failure until it succeeds, the attempts run out or
     * {@code shouldCancel} says stop.
     *
     * <p>An {@link Error} the action throws or reports is not repeated: a thrown one passes straight
     * through, and a reported one — see {@link #reportedError} — ends the retries at once. Doing the
     * same again only repeats a broken JVM or broken code (ADR-0013). An {@code Error} a storage wrapped
     * in an exception of its own is that storage's failure, retried like any other (#129).
     *
     * @param action       the operation to run
     * @param shouldCancel checked before each attempt and each pause
     * @param <T>          the action's result type
     * @return the action's result
     * @throws InterruptedException if the current thread is interrupted before, during, or between attempts
     */
    <T> T execute(Callable<T> action, BooleanSupplier shouldCancel) throws InterruptedException;

    default void execute(Runnable action, BooleanSupplier shouldCancel) throws InterruptedException {
        execute(() -> {
            action.run();
            return null;
        }, shouldCancel);
    }

    /**
     * The {@link Error} a failure reports: the failure itself, or what is left of it once the wrappers
     * that only carry a failure are taken off — the {@code ExecutionException} and
     * {@code CompletionException} of a future, and the {@link RetryExhaustedException} of a retry
     * layer, this one's or the spill decorator's.
     *
     * <p>The walk stops at anything else. An {@code Error} a storage wrapped in an exception of its own
     * is that storage's failure, retried like any other (#129), and a
     * {@code SpilledToBufferException} is an outcome, not a failure: the batch is in the buffer. The
     * retry layer and the exporter ask the same question, so what is not repeated is exactly what fails
     * the session (ADR-0013).
     *
     * @param failure the failure as caught; may be null
     * @return the reported {@code Error}, or {@code null} if the failure reports none
     */
    static @Nullable Error reportedError(@Nullable Throwable failure) {
        for (Throwable t : ExceptionUtils.causeChain(failure)) {
            if (t instanceof Error error) {
                return error;
            }
            if (!(t instanceof ExecutionException || t instanceof CompletionException
                    || t instanceof RetryExhaustedException)) {
                return null;
            }
        }
        return null;
    }
}
