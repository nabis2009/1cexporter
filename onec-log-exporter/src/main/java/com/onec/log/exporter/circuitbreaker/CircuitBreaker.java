package com.onec.log.exporter.circuitbreaker;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

public final class CircuitBreaker implements AutoCloseable {

    private static final String METRIC_PREFIX = "onec.log.circuit.breaker.";
    private static final String METRIC_CALLS = METRIC_PREFIX + "calls";
    private static final String CALLS_DESCRIPTION = "Total circuit breaker calls by outcome";
    private static final String TAG_NAME = "name";
    private static final String TAG_OUTCOME = "outcome";
    private static final String TAG_FROM = "from";
    private static final String TAG_TO = "to";

    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final String name;
    private final int failureThreshold;
    private final Duration waitDurationInOpenState;
    private final int permittedCallsInHalfOpen;

    private final AtomicReference<State> state = new AtomicReference<>(State.CLOSED);
    private final AtomicInteger failureCount = new AtomicInteger(0);
    private final AtomicLong openedAt = new AtomicLong(0);
    private final AtomicInteger halfOpenCalls = new AtomicInteger(0);
    private final AtomicInteger halfOpenSuccesses = new AtomicInteger(0);
    private final ReentrantLock halfOpenLock = new ReentrantLock();

    @Nullable private final Counter failuresCounter;
    @Nullable private final Counter callsSuccessCounter;
    @Nullable private final Counter callsFailureCounter;
    @Nullable private final Counter callsRejectedCounter;
    @Nullable private final Counter transitionClosedToOpen;
    @Nullable private final Counter transitionOpenToHalfOpen;
    @Nullable private final Counter transitionHalfOpenToClosed;
    @Nullable private final Counter transitionHalfOpenToOpen;

    @Nullable private final MeterRegistry meterRegistry;
    private final List<Meter> registeredMeters = new ArrayList<>();

    private CircuitBreaker(Builder builder) {
        this.name = builder.name;
        this.failureThreshold = builder.failureThreshold;
        this.waitDurationInOpenState = builder.waitDurationInOpenState;
        this.permittedCallsInHalfOpen = builder.permittedCallsInHalfOpen;
        this.meterRegistry = builder.meterRegistry;

        if (meterRegistry != null) {
            Gauge stateGauge = Gauge.builder(METRIC_PREFIX + "state", this, cb -> cb.getState().ordinal())
                    .tag(TAG_NAME, name)
                    .description("Current circuit breaker state (0=CLOSED, 1=OPEN, 2=HALF_OPEN)")
                    .register(meterRegistry);
            registeredMeters.add(stateGauge);

            this.failuresCounter = Counter.builder(METRIC_PREFIX + "failures")
                    .tag(TAG_NAME, name)
                    .description("Total number of recorded failures")
                    .register(meterRegistry);
            registeredMeters.add(failuresCounter);

            this.callsSuccessCounter = Counter.builder(METRIC_CALLS)
                    .tag(TAG_NAME, name)
                    .tag(TAG_OUTCOME, "success")
                    .description(CALLS_DESCRIPTION)
                    .register(meterRegistry);
            registeredMeters.add(callsSuccessCounter);

            this.callsFailureCounter = Counter.builder(METRIC_CALLS)
                    .tag(TAG_NAME, name)
                    .tag(TAG_OUTCOME, "failure")
                    .description(CALLS_DESCRIPTION)
                    .register(meterRegistry);
            registeredMeters.add(callsFailureCounter);

            this.callsRejectedCounter = Counter.builder(METRIC_CALLS)
                    .tag(TAG_NAME, name)
                    .tag(TAG_OUTCOME, "rejected")
                    .description(CALLS_DESCRIPTION)
                    .register(meterRegistry);
            registeredMeters.add(callsRejectedCounter);

            this.transitionClosedToOpen = createTransitionCounter(meterRegistry, State.CLOSED, State.OPEN);
            this.transitionOpenToHalfOpen = createTransitionCounter(meterRegistry, State.OPEN, State.HALF_OPEN);
            this.transitionHalfOpenToClosed = createTransitionCounter(meterRegistry, State.HALF_OPEN, State.CLOSED);
            this.transitionHalfOpenToOpen = createTransitionCounter(meterRegistry, State.HALF_OPEN, State.OPEN);
            registeredMeters.add(transitionClosedToOpen);
            registeredMeters.add(transitionOpenToHalfOpen);
            registeredMeters.add(transitionHalfOpenToClosed);
            registeredMeters.add(transitionHalfOpenToOpen);
        } else {
            this.failuresCounter = null;
            this.callsSuccessCounter = null;
            this.callsFailureCounter = null;
            this.callsRejectedCounter = null;
            this.transitionClosedToOpen = null;
            this.transitionOpenToHalfOpen = null;
            this.transitionHalfOpenToClosed = null;
            this.transitionHalfOpenToOpen = null;
        }
    }

    private Counter createTransitionCounter(MeterRegistry meterRegistry, State from, State to) {
        return Counter.builder(METRIC_PREFIX + "state.transitions")
                .tag(TAG_NAME, name)
                .tag(TAG_FROM, from.name())
                .tag(TAG_TO, to.name())
                .description("Circuit breaker state transitions")
                .register(meterRegistry);
    }

    @Override
    public void close() {
        if (meterRegistry == null) {
            return;
        }
        for (Meter meter : registeredMeters) {
            meterRegistry.remove(meter);
        }
        registeredMeters.clear();
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    public <T> T execute(Callable<T> callable) throws Exception {
        return execute(callable, _ -> true);
    }

    /**
     * Executes {@code callable} through the breaker, counting a thrown exception as a failure only
     * when {@code countAsFailure} accepts it. Use this to exclude non-retryable client errors (e.g.
     * HTTP 4xx) from the breaker's health accounting: they indicate a bad request, not an unhealthy
     * backend, so they must not trip the breaker. The exception is always rethrown regardless.
     *
     * @param countAsFailure predicate over the thrown exception; {@code false} means "do not count"
     */
    public <T> T execute(Callable<T> callable, Predicate<Throwable> countAsFailure) throws Exception {
        Objects.requireNonNull(callable, "callable must not be null");
        Objects.requireNonNull(countAsFailure, "countAsFailure must not be null");

        if (!tryAcquirePermission()) {
            throw new CircuitBreakerOpenException(name, getRemainingWaitDuration());
        }

        try {
            T result = callable.call();
            onSuccess();
            return result;
        } catch (Exception e) {
            if (countAsFailure.test(e)) {
                onFailure();
            }
            throw e;
        }
    }

    public void execute(Runnable runnable) throws Exception {
        execute(() -> {
            runnable.run();
            return null;
        });
    }

    private boolean tryAcquirePermission() {
        State currentState = state.get();

        boolean permitted = switch (currentState) {
            case CLOSED -> true;
            case OPEN -> tryTransitionToHalfOpen();
            case HALF_OPEN -> acquireHalfOpenPermit();
        };

        if (!permitted && callsRejectedCounter != null) {
            callsRejectedCounter.increment();
        }

        return permitted;
    }

    private boolean tryTransitionToHalfOpen() {
        long openTime = openedAt.get();
        long elapsed = System.currentTimeMillis() - openTime;

        if (elapsed < waitDurationInOpenState.toMillis()) {
            return false;
        }

        halfOpenLock.lock();
        try {
            if (state.get() == State.OPEN) {
                halfOpenCalls.set(0);
                halfOpenSuccesses.set(0);
                state.set(State.HALF_OPEN);
                recordStateTransition(State.OPEN, State.HALF_OPEN);
            }
            if (state.get() == State.HALF_OPEN) {
                return halfOpenCalls.incrementAndGet() <= permittedCallsInHalfOpen;
            }
            return false;
        } finally {
            halfOpenLock.unlock();
        }
    }

    private boolean acquireHalfOpenPermit() {
        halfOpenLock.lock();
        try {
            if (state.get() != State.HALF_OPEN) {
                return state.get() == State.CLOSED;
            }
            return halfOpenCalls.incrementAndGet() <= permittedCallsInHalfOpen;
        } finally {
            halfOpenLock.unlock();
        }
    }

    private void onSuccess() {
        if (callsSuccessCounter != null) {
            callsSuccessCounter.increment();
        }

        State currentState = state.get();

        if (currentState == State.HALF_OPEN) {
            halfOpenLock.lock();
            try {
                if (state.get() == State.HALF_OPEN) {
                    int successes = halfOpenSuccesses.incrementAndGet();
                    if (successes >= permittedCallsInHalfOpen) {
                        transitionToClosed();
                    }
                }
            } finally {
                halfOpenLock.unlock();
            }
        } else if (currentState == State.CLOSED) {
            int current = failureCount.get();
            if (current > 0 && state.get() == State.CLOSED) {
                failureCount.compareAndSet(current, 0);
            }
        }
    }

    private void onFailure() {
        if (callsFailureCounter != null) {
            callsFailureCounter.increment();
        }
        if (failuresCounter != null) {
            failuresCounter.increment();
        }

        State currentState = state.get();

        if (currentState == State.HALF_OPEN) {
            halfOpenLock.lock();
            try {
                if (state.get() == State.HALF_OPEN) {
                    transitionToOpen();
                }
            } finally {
                halfOpenLock.unlock();
            }
        } else if (currentState == State.CLOSED && failureCount.incrementAndGet() >= failureThreshold
                && state.get() == State.CLOSED) {
            transitionToOpen();
        }
    }

    private void transitionToOpen() {
        if (state.compareAndSet(State.CLOSED, State.OPEN)) {
            openedAt.set(System.currentTimeMillis());
            failureCount.set(0);
            recordStateTransition(State.CLOSED, State.OPEN);
        } else if (state.compareAndSet(State.HALF_OPEN, State.OPEN)) {
            openedAt.set(System.currentTimeMillis());
            failureCount.set(0);
            recordStateTransition(State.HALF_OPEN, State.OPEN);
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
        Counter counter = switch (from) {
            case CLOSED -> to == State.OPEN ? transitionClosedToOpen : null;
            case OPEN -> to == State.HALF_OPEN ? transitionOpenToHalfOpen : null;
            case HALF_OPEN -> resolveHalfOpenTransition(to);
        };
        if (counter != null) {
            counter.increment();
        }
    }

    @Nullable
    private Counter resolveHalfOpenTransition(State to) {
        if (to == State.CLOSED) return transitionHalfOpenToClosed;
        if (to == State.OPEN) return transitionHalfOpenToOpen;
        return null;
    }

    private Duration getRemainingWaitDuration() {
        long elapsed = System.currentTimeMillis() - openedAt.get();
        long remaining = waitDurationInOpenState.toMillis() - elapsed;
        return Duration.ofMillis(Math.max(0, remaining));
    }

    public State getState() {
        return state.get();
    }

    public String getName() {
        return name;
    }

    public int getFailureCount() {
        return failureCount.get();
    }

    public void reset() {
        state.set(State.CLOSED);
        failureCount.set(0);
        halfOpenCalls.set(0);
        halfOpenSuccesses.set(0);
    }

    public void recordSuccess() {
        onSuccess();
    }

    public void recordFailure() {
        onFailure();
    }

    /**
     * Checks if a call is permitted by the circuit breaker.
     * <p>Note: if the call is rejected (circuit is OPEN and wait duration has not elapsed),
     * the {@code calls[rejected]} metric counter is incremented as a side effect.</p>
     */
    public boolean isCallPermitted() {
        return tryAcquirePermission();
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
