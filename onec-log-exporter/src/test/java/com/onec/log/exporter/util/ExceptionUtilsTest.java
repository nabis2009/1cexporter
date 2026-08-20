package com.onec.log.exporter.util;

import com.onec.log.core.exception.StorageException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class ExceptionUtilsTest {

    @Test
    @DisplayName("A single wrapper layer is stripped")
    void unwrapsSingleLayer() {
        var cause = new StorageException("backend down");
        assertSame(cause, ExceptionUtils.unwrapCompletion(new CompletionException(cause)));
        assertSame(cause, ExceptionUtils.unwrapCompletion(new ExecutionException(cause)));
    }

    /**
     * The behavioural change this helper introduces: the previous per-site unwrappers stopped after
     * one layer of each type, so a batch that travelled through {@code join()} inside {@code get()}
     * surfaced as a bare {@code CompletionException}. On the spill path that meant the nested
     * {@code StorageException} was not recognised as retriable — the batch was accounted lost
     * instead of spilled.
     */
    @Test
    @DisplayName("Nested wrappers are stripped down to the real cause")
    void unwrapsNestedWrappers() {
        var cause = new StorageException("backend down");
        Throwable doubleWrapped = new ExecutionException(new CompletionException(cause));
        assertSame(cause, ExceptionUtils.unwrapCompletion(doubleWrapped));

        Throwable tripleWrapped = new CompletionException(
                new ExecutionException(new CompletionException(cause)));
        assertSame(cause, ExceptionUtils.unwrapCompletion(tripleWrapped));
    }

    @Test
    @DisplayName("Non-wrapper exceptions are returned as-is")
    void leavesNonWrappersAlone() {
        var io = new IOException("socket closed", new IllegalStateException("inner"));
        assertSame(io, ExceptionUtils.unwrapCompletion(io));
        assertSame(null, ExceptionUtils.unwrapCompletion(null));
    }

    @Test
    @DisplayName("A wrapper without a cause is returned as-is")
    void handlesWrapperWithoutCause() {
        var empty = new CompletionException(null);
        assertSame(empty, ExceptionUtils.unwrapCompletion(empty));
    }

    /** A malformed chain must terminate the loop rather than spin forever. */
    @Test
    @DisplayName("A self-referential cause does not loop")
    void handlesSelfReferentialCause() {
        var selfReferential = new CompletionException("self", null) {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(2),
                () -> assertSame(selfReferential, ExceptionUtils.unwrapCompletion(selfReferential)));
    }

    /**
     * A cycle longer than one hop — {@code a → b → a}, which {@code initCause} does not forbid —
     * is not caught by the self-reference check, so the depth cap has to end it.
     */
    @Test
    @DisplayName("A two-node cause cycle does not loop")
    void handlesCauseCycle() {
        // Subclassed because CompletionException's constructors are protected, and the
        // single-argument form is the one that leaves the cause open for initCause().
        var first = new CompletionException("first") {};
        var second = new CompletionException("second") {};
        first.initCause(second);
        second.initCause(first);

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(2),
                () -> ExceptionUtils.unwrapCompletion(first));
    }
}
