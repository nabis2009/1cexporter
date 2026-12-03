package com.onec.log.exporter.util;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Helpers for the exception plumbing shared by the write path and the modules built on it.
 */
public final class ExceptionUtils {

    private ExceptionUtils() {}

    /**
     * The cause chain from {@code thrown} down to the root, in that order, each link once.
     *
     * <p>Stops at the first link it has already seen. {@code Throwable.initCause} rejects only
     * direct self-causation, so a ring of two or more links ({@code a.initCause(b);
     * b.initCause(a)}) is legal, and an overridable {@code getCause()} can return {@code this}
     * anyway; a walk without the check would spin forever on either. Walks down a cause chain go
     * through here so that the guard lives in one place.
     *
     * @param thrown the exception to start from; may be null
     * @return the links of the chain in order; empty for {@code null}
     */
    public static List<Throwable> causeChain(@Nullable Throwable thrown) {
        List<Throwable> chain = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = thrown; t != null && seen.add(t); t = t.getCause()) {
            chain.add(t);
        }
        return chain;
    }

    /**
     * Finds the first link of the cause chain, {@code thrown} itself included, that is an instance
     * of {@code type}.
     *
     * @param thrown the exception to start from; may be null
     * @param type   the type to look for
     * @param <T>    the type to look for
     * @return the link found, or {@code null} when the chain has none
     */
    public static <T extends Throwable> @Nullable T findCause(@Nullable Throwable thrown,
                                                              Class<T> type) {
        for (Throwable t : causeChain(thrown)) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }

    /**
     * Strips the {@link CompletionException} / {@link ExecutionException} wrappers that
     * {@code CompletableFuture.join()} and {@code get()} add, returning the exception the caller
     * actually needs to classify.
     *
     * <p>Unwraps <em>all</em> such layers, not one: a batch that travels through
     * {@code join()} inside {@code get()} arrives double-wrapped, and stopping early hides the real
     * cause — a nested non-retryable {@code StorageException} would then count against the circuit
     * breaker, and a nested {@code Error} would pass for a spillable exception.
     *
     * <p>A malformed exception chain cannot spin here: the walk goes through {@link #causeChain}.
     * A chain made of wrappers only — one without a cause, or a ring of them — yields its last
     * wrapper.
     *
     * @param thrown the exception as caught; may be null
     * @return the innermost non-wrapper cause, or {@code thrown} itself when it is not a wrapper
     */
    public static @Nullable Throwable unwrapCompletion(@Nullable Throwable thrown) {
        List<Throwable> chain = causeChain(thrown);
        for (Throwable t : chain) {
            if (!(t instanceof CompletionException || t instanceof ExecutionException)) {
                return t;
            }
        }
        return chain.isEmpty() ? thrown : chain.getLast();
    }

    /**
     * Class and message of the deepest link in the cause chain that carries a message of its own,
     * falling back to the root cause's simple class name when no link has one (ADR-0004, #130).
     *
     * <p>A message equal to {@code cause.toString()} — what {@code new RuntimeException(cause)}
     * generates automatically — is treated as a wrapper repeat rather than a message of its own.
     *
     * @param thrown the exception to describe; may be null
     * @return concise human-readable reason, or {@code "unknown"} for {@code null}
     */
    public static String describeFailure(@Nullable Throwable thrown) {
        List<Throwable> chain = causeChain(thrown);
        if (chain.isEmpty()) {
            return "unknown";
        }
        for (Throwable t : chain.reversed()) {
            if (hasOwnMessage(t)) {
                return t.getClass().getSimpleName() + ": " + t.getMessage();
            }
        }
        return chain.getLast().getClass().getSimpleName();
    }

    /** True when {@code t}'s message is non-blank and not merely {@code t.getCause().toString()}. */
    private static boolean hasOwnMessage(Throwable t) {
        String message = t.getMessage();
        Throwable cause = t.getCause();
        return message != null && !message.isBlank()
                && (cause == null || !message.equals(cause.toString()));
    }
}
