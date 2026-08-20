package com.onec.log.exporter.util;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Helpers for the exception plumbing shared by the write path.
 */
public final class ExceptionUtils {

    /** Upper bound on {@link #unwrapCompletion} iterations; guards against a cyclic cause chain. */
    private static final int MAX_UNWRAP_DEPTH = 16;

    private ExceptionUtils() {}

    /**
     * Strips the {@link CompletionException} / {@link ExecutionException} wrappers that
     * {@code CompletableFuture.join()} and {@code get()} add, returning the exception the caller
     * actually needs to classify.
     *
     * <p>Unwraps <em>all</em> such layers, not one: a batch that travels through
     * {@code join()} inside {@code get()} arrives double-wrapped, and stopping early hides the real
     * cause — a nested {@code StorageException} would then be treated as non-retriable and dropped
     * instead of spilled.
     *
     * <p>A malformed exception chain cannot spin here forever: a self-referential cause
     * ({@code e.getCause() == e}) ends the loop, and {@link #MAX_UNWRAP_DEPTH} bounds the longer
     * cycles that {@code initCause} still permits ({@code a → b → a}). Real chains are two or three
     * layers deep, so the cap never truncates a legitimate one.
     *
     * @param thrown the exception as caught; may be null
     * @return the innermost non-wrapper cause, or {@code thrown} itself when it is not a wrapper
     */
    public static Throwable unwrapCompletion(Throwable thrown) {
        Throwable cause = thrown;
        for (int depth = 0; depth < MAX_UNWRAP_DEPTH; depth++) {
            if (!(cause instanceof CompletionException || cause instanceof ExecutionException)
                    || cause.getCause() == null || cause.getCause() == cause) {
                break;
            }
            cause = cause.getCause();
        }
        return cause;
    }
}
