package com.onec.log.exporter.circuitbreaker;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Stops calls to a storage after consecutive failures, waits, then lets a limited number of trial calls
 * through (HALF_OPEN) and closes once that many of them succeed.
 *
 * <p>Every call let through ends in exactly one outcome, recorded against the state it was let through in:
 * a success, a counted failure, or a neutral outcome that the breaker treats as if the call never happened.
 * Only {@link #execute(Callable, Predicate)} and {@link #executeAsync} guarantee that; a trial
 * call left without an outcome is kept, and once every trial call is kept the breaker rejects every call
 * until it is recreated (issue #125).
 *
 * <p>Metrics: a breaker built with a {@link Builder#meterRegistry registry} registers its own
 * {@link CircuitBreakerMeters}, tagged {@code name} only. A breaker owned by an exporter's storage is built
 * without one: the exporter session registers the meters under the exporter's tags and installs them as
 * the {@link #setMetricsListener listener} (issue #115, ADR-0011).
 */
public final class CircuitBreaker implements AutoCloseable {

    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    /** What became of a call, as the breaker's metrics count it. A neutral outcome is not counted. */
    public enum CallOutcome {
        SUCCESS,
        FAILURE,
        REJECTED
    }

    /**
     * Told what the breaker counts: every call's outcome and every state transition.
     *
     * <p>Called on the caller's thread, inside the breaker's accounting — at times under its half-open lock —
     * so it must be quick and must not throw or call back into the breaker.
     */
    public interface MetricsListener {

        /**
         * A call let through ended, or a call was rejected.
         *
         * @param outcome what became of it
         */
        void onCall(CallOutcome outcome);

        /**
         * The breaker moved from one state to another.
         *
         * @param from the state left
         * @param to   the state entered
         */
        void onTransition(State from, State to);
    }

    private final String name;
    private final int failureThreshold;
    private final Duration waitDurationInOpenState;
    private final int permittedCallsInHalfOpen;

    private final AtomicReference<State> state = new AtomicReference<>(State.CLOSED);
    private final AtomicInteger failureCount = new AtomicInteger(0);
    private final AtomicLong openedAt = new AtomicLong(0);
    /** Trial calls of the current episode taken and not handed back: in flight plus succeeded. */
    private final AtomicInteger halfOpenCalls = new AtomicInteger(0);
    private final AtomicInteger halfOpenSuccesses = new AtomicInteger(0);
    /** Numbers the half-open episodes; a trial call carries the number of the episode that let it through. */
    private final AtomicLong halfOpenEpisode = new AtomicLong(0);
    private final ReentrantLock halfOpenLock = new ReentrantLock();

    /** The meters this breaker registered itself, tagged {@code name}; null when built without a registry. */
    @Nullable private final CircuitBreakerMeters ownMeters;
    @Nullable private volatile MetricsListener metricsListener;

    /** How the breaker let a call through, which decides what its outcome counts toward, or that it did not. */
    private sealed interface Admission permits Untied, Trial, Rejected {
    }

    /** Tied to no half-open episode. */
    private enum Untied implements Admission {
        /** Let through while CLOSED: its outcome never counts toward a half-open episode. */
        CLOSED,
        /** Not a call: an outcome recorded by hand through the deprecated API, which counts toward the current episode. */
        BY_HAND
    }

    /** A trial call, let through by the half-open episode numbered {@code episode}. */
    private record Trial(long episode) implements Admission {
    }

    /** Not let through; {@code exception} is what the caller gets, built in the state that rejected the call. */
    private record Rejected(CircuitBreakerOpenException exception) implements Admission {
    }

    private CircuitBreaker(Builder builder) {
        this.name = builder.name;
        this.failureThreshold = builder.failureThreshold;
        this.waitDurationInOpenState = builder.waitDurationInOpenState;
        this.permittedCallsInHalfOpen = builder.permittedCallsInHalfOpen;
        this.ownMeters = builder.meterRegistry == null ? null
                : new CircuitBreakerMeters(builder.meterRegistry, name, Tags.empty(), () -> state.get().ordinal());
    }

    /** Removes the meters this breaker registered itself, if any. Idempotent. */
    @Override
    public void close() {
        if (ownMeters != null) {
            ownMeters.remove();
        }
    }

    /**
     * Installs the listener told of every call outcome and state transition, replacing the previous one.
     *
     * <p>The exporter session installs the meters it keeps for this breaker's storage and removes them when
     * the session ends (ADR-0011). The meters a breaker registered itself are told regardless.
     *
     * @param listener the listener; null removes it
     */
    public void setMetricsListener(@Nullable MetricsListener listener) {
        this.metricsListener = listener;
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    public <T> T execute(Callable<T> callable) throws Exception {
        return execute(callable, _ -> true);
    }

    /**
     * Executes {@code callable} through the breaker, counting what it throws as a failure only when
     * {@code countAsFailure} accepts it. Use this to exclude non-retryable client errors (e.g. HTTP 4xx)
     * from the breaker's health accounting: they indicate a bad request, not an unhealthy backend, so they
     * must not trip the breaker. What was thrown is always rethrown as is.
     *
     * <p>A thrown exception the predicate declines is a neutral outcome: the breaker treats the call as if
     * it never happened. In HALF_OPEN that hands the trial call back, and the next call becomes the trial
     * instead. An {@link Error} goes through the same predicate as an exception.
     *
     * @param countAsFailure predicate over what was thrown; {@code false} means a neutral outcome
     * @throws CircuitBreakerOpenException if the breaker does not let the call through
     */
    public <T> T execute(Callable<T> callable, Predicate<Throwable> countAsFailure) throws Exception {
        Objects.requireNonNull(callable, "callable must not be null");
        Objects.requireNonNull(countAsFailure, "countAsFailure must not be null");

        Admission admission = acquirePermission();
        if (admission instanceof Rejected rejected) {
            throw rejected.exception();
        }

        T result;
        try {
            result = callable.call();
        } catch (Throwable thrown) { // NOSONAR - an Error must end the call too, or its trial call is kept
            onThrown(admission, thrown, countAsFailure);
            throw thrown;
        }
        onSuccess(admission);
        return result;
    }

    public void execute(Runnable runnable) throws Exception {
        execute(() -> {
            runnable.run();
            return null;
        });
    }

    /**
     * Starts {@code operation} through the breaker and records its outcome when the stage it returns
     * completes, not when it is started. Every failure counts.
     *
     * <p>A rejection, and anything {@code operation} throws instead of returning a stage, completes the
     * returned future exceptionally rather than being thrown. A stage that never completes keeps its trial
     * call in HALF_OPEN.
     *
     * @param operation starts the call; must not return null
     * @return a future completed like the stage, after its outcome is recorded; failed with
     *         {@link CircuitBreakerOpenException} if the breaker does not let the call through
     */
    public <T> CompletableFuture<T> executeAsync(Supplier<? extends CompletionStage<T>> operation) {
        Objects.requireNonNull(operation, "operation must not be null");

        Admission admission = acquirePermission();
        if (admission instanceof Rejected rejected) {
            return CompletableFuture.failedFuture(rejected.exception());
        }

        CompletableFuture<T> started;
        try {
            started = operation.get().toCompletableFuture();
        } catch (Throwable thrown) { // NOSONAR - a call that failed to start still ends its trial call
            onFailure(admission);
            return CompletableFuture.failedFuture(thrown);
        }
        return started.whenComplete((_, thrown) -> {
            if (thrown == null) {
                onSuccess(admission);
            } else {
                onFailure(admission);
            }
        });
    }

    /** Lets a call through or not. */
    private Admission acquirePermission() {
        Admission admission = switch (state.get()) {
            case CLOSED -> Untied.CLOSED;
            case OPEN -> tryTransitionToHalfOpen();
            case HALF_OPEN -> acquireHalfOpenPermit();
        };

        if (admission instanceof Rejected) {
            reportCall(CallOutcome.REJECTED);
        }

        return admission;
    }

    private Admission tryTransitionToHalfOpen() {
        Duration remainingWait = getRemainingWaitDuration();
        if (!remainingWait.isZero()) {
            return rejectedWhileOpen(remainingWait);
        }

        halfOpenLock.lock();
        try {
            // Checked again under the lock: a trial call that failed in between reopened the breaker
            // with a fresh wait.
            if (state.get() == State.OPEN && getRemainingWaitDuration().isZero()) {
                halfOpenEpisode.incrementAndGet();
                halfOpenCalls.set(0);
                halfOpenSuccesses.set(0);
                state.set(State.HALF_OPEN);
                recordStateTransition(State.OPEN, State.HALF_OPEN);
            }
            return takeHalfOpenPermit();
        } finally {
            halfOpenLock.unlock();
        }
    }

    private Admission acquireHalfOpenPermit() {
        halfOpenLock.lock();
        try {
            return takeHalfOpenPermit();
        } finally {
            halfOpenLock.unlock();
        }
    }

    /** Takes a trial call of the current episode; the caller holds {@link #halfOpenLock}. */
    private Admission takeHalfOpenPermit() {
        State current = state.get();
        if (current == State.CLOSED) {
            return Untied.CLOSED;
        }
        if (current == State.OPEN) {
            return rejectedWhileOpen(getRemainingWaitDuration());
        }
        // A rejected call must leave the count as it was: a trial call handed back frees one permit, and
        // the count must not be already past the limit when it does.
        if (halfOpenCalls.get() >= permittedCallsInHalfOpen) {
            return new Rejected(CircuitBreakerOpenException.trialCallsTaken(name));
        }
        halfOpenCalls.incrementAndGet();
        return new Trial(halfOpenEpisode.get());
    }

    private Rejected rejectedWhileOpen(Duration remainingWait) {
        return new Rejected(new CircuitBreakerOpenException(name, remainingWait));
    }

    /**
     * Whether the outcome of a call let through as {@code admission} counts toward the current half-open
     * episode: a call let through before it — in CLOSED or in an earlier episode — says nothing about the
     * storage now. The caller holds {@link #halfOpenLock}.
     */
    private boolean countsInHalfOpen(Admission admission) {
        return state.get() == State.HALF_OPEN
                && (admission == Untied.BY_HAND
                        || admission instanceof Trial(long episode) && episode == halfOpenEpisode.get());
    }

    /**
     * Applies {@code effect} under {@link #halfOpenLock} if the outcome of a call let through as
     * {@code admission} counts toward the current half-open episode.
     *
     * <p>The caller reads HALF_OPEN before taking the lock. If the breaker leaves HALF_OPEN in between, the
     * outcome is dropped, and that is still an order it could have come in: a call let through before the
     * episode as if a moment earlier, while HALF_OPEN ignored it; a trial call of the current episode as if
     * a moment later, in OPEN — the breaker cannot close while one of its trial calls is in flight, short of
     * an outcome recorded by hand.
     */
    private void inCurrentEpisode(Admission admission, Runnable effect) {
        halfOpenLock.lock();
        try {
            if (countsInHalfOpen(admission)) {
                effect.run();
            }
        } finally {
            halfOpenLock.unlock();
        }
    }

    private void onThrown(Admission admission, Throwable thrown, Predicate<Throwable> countAsFailure) {
        boolean counted = true;
        try {
            counted = countAsFailure.test(thrown);
        } finally {
            if (counted) {
                onFailure(admission);
            } else {
                onNeutral(admission);
            }
        }
    }

    private void onSuccess(Admission admission) {
        reportCall(CallOutcome.SUCCESS);

        State currentState = state.get();

        if (currentState == State.HALF_OPEN) {
            inCurrentEpisode(admission, () -> {
                if (halfOpenSuccesses.incrementAndGet() >= permittedCallsInHalfOpen) {
                    transitionToClosed();
                }
            });
        } else if (currentState == State.CLOSED) {
            int current = failureCount.get();
            if (current > 0 && state.get() == State.CLOSED) {
                failureCount.compareAndSet(current, 0);
            }
        }
    }

    private void onFailure(Admission admission) {
        reportCall(CallOutcome.FAILURE);

        State currentState = state.get();

        if (currentState == State.HALF_OPEN) {
            inCurrentEpisode(admission, this::transitionToOpenLocked);
        } else if (currentState == State.CLOSED && failureCount.incrementAndGet() >= failureThreshold
                && state.get() == State.CLOSED) {
            openFromClosed();
        }
    }

    /** A neutral outcome hands its trial call back, so the next call takes it. */
    private void onNeutral(Admission admission) {
        if (state.get() == State.HALF_OPEN) {
            inCurrentEpisode(admission, halfOpenCalls::decrementAndGet);
        }
    }

    private void openFromClosed() {
        halfOpenLock.lock();
        try {
            if (state.get() == State.CLOSED && failureCount.get() >= failureThreshold) {
                transitionToOpenLocked();
            }
        } finally {
            halfOpenLock.unlock();
        }
    }

    /**
     * Transitions CLOSED or HALF_OPEN to OPEN. Caller holds {@link #halfOpenLock}.
     *
     * <p>{@link #openedAt} is stamped before {@link #state} becomes {@link State#OPEN} so that neither
     * the lock-free fast path in {@link #tryTransitionToHalfOpen} nor {@link #getProbeState} can ever
     * observe {@code OPEN} paired with a previous episode's timestamp and skip the wait (#127).
     */
    private void transitionToOpenLocked() {
        State previous = state.get();
        if (previous == State.CLOSED || previous == State.HALF_OPEN) {
            openedAt.set(System.nanoTime());
            failureCount.set(0);
            state.set(State.OPEN);
            recordStateTransition(previous, State.OPEN);
        }
    }

    private void transitionToClosed() {
        if (state.compareAndSet(State.HALF_OPEN, State.CLOSED)) {
            failureCount.set(0);
            halfOpenCalls.set(0);
            halfOpenSuccesses.set(0);
            recordStateTransition(State.HALF_OPEN, State.CLOSED);
        }
    }

    private void recordStateTransition(State from, State to) {
        if (ownMeters != null) {
            ownMeters.onTransition(from, to);
        }
        MetricsListener listener = metricsListener;
        if (listener != null) {
            listener.onTransition(from, to);
        }
    }

    private void reportCall(CallOutcome outcome) {
        if (ownMeters != null) {
            ownMeters.onCall(outcome);
        }
        MetricsListener listener = metricsListener;
        if (listener != null) {
            listener.onCall(outcome);
        }
    }

    private Duration getRemainingWaitDuration() {
        long elapsedNanos = System.nanoTime() - openedAt.get();
        long remainingNanos = waitDurationInOpenState.toNanos() - elapsedNanos;
        return Duration.ofNanos(Math.max(0L, remainingNanos));
    }

    public State getState() {
        return state.get();
    }

    /**
     * Returns the state a call made right now would find, without making one.
     *
     * <p>Differs from {@link #getState()} in one case: OPEN whose wait has elapsed is reported as
     * {@link State#HALF_OPEN}. The breaker only leaves OPEN on a call ({@link #acquirePermission}),
     * so a caller that asks {@link #getState()} first and calls only when it is not OPEN never
     * calls at all — the spill replay did exactly that and, on an idle exporter with no fresh writes
     * to probe the backend, never replayed again (issue #112).
     *
     * <p>No side effects: no transition, no half-open permit taken, no rejected-call counter bumped
     * — unlike a call.
     *
     * @return the state as seen by a call made now
     */
    public State getProbeState() {
        State current = state.get();
        if (current == State.OPEN && getRemainingWaitDuration().isZero()) {
            return State.HALF_OPEN;
        }
        return current;
    }

    public String getName() {
        return name;
    }

    public int getFailureCount() {
        return failureCount.get();
    }

    public void reset() {
        halfOpenLock.lock();
        try {
            state.set(State.CLOSED);
            failureCount.set(0);
            halfOpenCalls.set(0);
            halfOpenSuccesses.set(0);
        } finally {
            halfOpenLock.unlock();
        }
    }

    /**
     * Records a success of a call made outside the breaker.
     *
     * @deprecated since 2.9.0, scheduled for removal in 3.0. An outcome recorded by hand is tied to no
     * call: a call let through by {@link #isCallPermitted} that does not end in exactly one recorded
     * outcome keeps its trial call in HALF_OPEN, and once every trial call is kept so the breaker rejects
     * every call until it is recreated (issue #125). Use {@link #execute(Callable, Predicate)} or
     * {@link #executeAsync}.
     */
    @Deprecated(since = "2.9.0", forRemoval = true)
    public void recordSuccess() {
        onSuccess(Untied.BY_HAND);
    }

    /**
     * Records a failure of a call made outside the breaker.
     *
     * @deprecated since 2.9.0, scheduled for removal in 3.0, for the reason given on
     * {@link #recordSuccess}. Use {@link #execute(Callable, Predicate)} or {@link #executeAsync}.
     */
    @Deprecated(since = "2.9.0", forRemoval = true)
    public void recordFailure() {
        onFailure(Untied.BY_HAND);
    }

    /**
     * Lets a call through or not, taking a trial call in HALF_OPEN.
     * <p>Note: if the call is rejected, the {@code calls[rejected]} metric counter is incremented as a
     * side effect.</p>
     *
     * @deprecated since 2.9.0, scheduled for removal in 3.0, for the reason given on
     * {@link #recordSuccess}. Use {@link #execute(Callable, Predicate)} or {@link #executeAsync}.
     */
    @Deprecated(since = "2.9.0", forRemoval = true)
    public boolean isCallPermitted() {
        return !(acquirePermission() instanceof Rejected);
    }

    public static final class Builder {
        private final String name;
        private int failureThreshold = 5;
        private Duration waitDurationInOpenState = Duration.ofSeconds(60);
        private int permittedCallsInHalfOpen = 3;
        @Nullable private MeterRegistry meterRegistry;

        private Builder(String name) {
            this.name = Objects.requireNonNull(name, "name must not be null");
        }

        public Builder meterRegistry(@Nullable MeterRegistry meterRegistry) {
            this.meterRegistry = meterRegistry;
            return this;
        }

        public Builder failureThreshold(int threshold) {
            if (threshold <= 0) {
                throw new IllegalArgumentException("failureThreshold must be > 0");
            }
            this.failureThreshold = threshold;
            return this;
        }

        public Builder waitDurationInOpenState(Duration duration) {
            Objects.requireNonNull(duration, "duration must not be null");
            if (duration.isNegative() || duration.isZero()) {
                throw new IllegalArgumentException("waitDurationInOpenState must be positive");
            }
            this.waitDurationInOpenState = duration;
            return this;
        }

        public Builder permittedCallsInHalfOpen(int calls) {
            if (calls <= 0) {
                throw new IllegalArgumentException("permittedCallsInHalfOpen must be > 0");
            }
            this.permittedCallsInHalfOpen = calls;
            return this;
        }

        public CircuitBreaker build() {
            return new CircuitBreaker(this);
        }
    }
}
