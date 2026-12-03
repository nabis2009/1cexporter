package com.onec.log.exporter.util;

import com.onec.log.core.exception.StorageException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    /**
     * A malformed chain must terminate the loop rather than spin forever. {@code initCause} rejects
     * self-causation, an overridden {@code getCause()} does not.
     */
    @Test
    @DisplayName("A self-referential cause does not loop")
    void handlesSelfReferentialCause() {
        var selfReferential = new CompletionException("self", null) {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> {
            assertEquals(List.of(selfReferential), ExceptionUtils.causeChain(selfReferential));
            assertNull(ExceptionUtils.findCause(selfReferential, IOException.class));
            assertSame(selfReferential, ExceptionUtils.unwrapCompletion(selfReferential));
        });
    }

    /**
     * A cycle longer than one hop — {@code a → b → a}, which {@code initCause} does not forbid.
     * The walk remembers the links it has passed, so the ring ends it.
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
                () -> assertSame(second, ExceptionUtils.unwrapCompletion(first)));
    }

    @Test
    @DisplayName("The cause chain lists every link once, top to root")
    void causeChainListsTheLinksInOrder() {
        var root = new IOException("root");
        var middle = new IllegalStateException("middle", root);
        var top = new RuntimeException("top", middle);

        assertEquals(List.of(top, middle, root), ExceptionUtils.causeChain(top));
        assertEquals(List.of(), ExceptionUtils.causeChain(null));
    }

    /**
     * {@code initCause} forbids only direct self-causation, so a two-link ring is built the
     * ordinary way. Both walks have to end on it: listing the chain and searching it, including a
     * search for a type the ring does not contain.
     */
    @Test
    @DisplayName("A ring of causes ends the walk")
    void causeChainAndFindCauseEndOnARing() {
        var outer = new IllegalStateException("outer");
        var inner = new IllegalArgumentException("inner");
        outer.initCause(inner);
        inner.initCause(outer);

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> {
            assertEquals(List.of(outer, inner), ExceptionUtils.causeChain(outer));
            assertSame(inner, ExceptionUtils.findCause(outer, IllegalArgumentException.class));
            assertNull(ExceptionUtils.findCause(outer, IOException.class));
        });
    }

    @Test
    @DisplayName("findCause looks through wrappers and at the exception itself")
    void findCauseLooksThroughWrappers() {
        var cause = new StorageException("backend down");
        Throwable wrapped = new CompletionException(new RuntimeException("wrap", cause));

        assertSame(cause, ExceptionUtils.findCause(wrapped, StorageException.class));
        assertSame(cause, ExceptionUtils.findCause(cause, StorageException.class));
        assertNull(ExceptionUtils.findCause(wrapped, IOException.class));
        assertNull(ExceptionUtils.findCause(null, IOException.class));
    }

    @Test
    @DisplayName("describeFailure picks the deepest cause with its own message (#130)")
    void describeFailurePicksDeepestOwnMessage() {
        var root = new IOException("Failed to connect to any of 2 ElasticSearch nodes.");
        var top = new StorageException("Max retries reached for write operation", root);
        assertEquals("IOException: Failed to connect to any of 2 ElasticSearch nodes.",
                ExceptionUtils.describeFailure(top));

        // Root with no message -> falls back to the nearest wrapper with its own message
        var silentRoot = new java.util.concurrent.TimeoutException();
        var wrapperWithMessage = new StorageException("Timed out after 5s", silentRoot);
        assertEquals("StorageException: Timed out after 5s",
                ExceptionUtils.describeFailure(wrapperWithMessage));

        // Wrapper built from new RuntimeException(cause) repeats cause.toString() -> ignored
        var autoMessageWrapper = new RuntimeException(silentRoot);
        assertEquals("TimeoutException", ExceptionUtils.describeFailure(autoMessageWrapper));

        // Null input
        assertEquals("unknown", ExceptionUtils.describeFailure(null));
    }
}
