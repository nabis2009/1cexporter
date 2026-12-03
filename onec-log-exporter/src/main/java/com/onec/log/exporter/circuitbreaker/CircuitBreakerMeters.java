package com.onec.log.exporter.circuitbreaker;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * The meters of one circuit breaker under {@code onec.log.circuit.breaker.*}: its state, its failures, its
 * calls by outcome and its state transitions.
 *
 * <p>One place for names, tags and descriptions, because two owners register them. A breaker built with a
 * registry registers its own set, tagged {@code name} only: the query services' breakers, one per process.
 * A storage's breaker is built without one, and the exporter session registers the set under the exporter's
 * tags and feeds it as the breaker's {@link CircuitBreaker.MetricsListener} — every storage of one backend
 * type has the same {@code name}, so meters tagged with it alone were shared by all of them (issue #115,
 * ADR-0011). Both sets carry the same descriptions: Prometheus takes one HELP per metric name.
 *
 * <p>All meters are registered up front, before the first call: a counter that appears on its first
 * increment is one whose first increment {@code increase()} never sees.
 */
public final class CircuitBreakerMeters implements CircuitBreaker.MetricsListener {

    private static final String PREFIX = "onec.log.circuit.breaker.";
    private static final String CALLS = PREFIX + "calls";
    private static final String CALLS_DESCRIPTION = "Total circuit breaker calls by outcome";
    private static final String TRANSITIONS = PREFIX + "state.transitions";
    private static final String TRANSITIONS_DESCRIPTION = "Circuit breaker state transitions";
    private static final String TAG_NAME = "name";
    private static final String TAG_OUTCOME = "outcome";
    private static final String TAG_FROM = "from";
    private static final String TAG_TO = "to";

    private final MeterRegistry registry;
    private final Gauge state;
    private final Counter failures;
    private final Counter callsSuccess;
    private final Counter callsFailure;
    private final Counter callsRejected;
    private final Counter closedToOpen;
    private final Counter openToHalfOpen;
    private final Counter halfOpenToClosed;
    private final Counter halfOpenToOpen;

    /**
     * Registers the meters.
     *
     * @param registry where to register them
     * @param name     the breaker name, the {@code name} tag of every meter
     * @param tags     the tags every meter carries besides {@code name}; empty for a breaker's own set
     * @param state    the breaker state as {@link CircuitBreaker.State#ordinal()}, read on scrape;
     *                 {@link Double#NaN} when there is no breaker to read
     */
    public CircuitBreakerMeters(MeterRegistry registry, String name, Tags tags, Supplier<Number> state) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(tags, "tags must not be null");
        Objects.requireNonNull(state, "state must not be null");
        Tags all = Tags.of(TAG_NAME, name).and(tags);
        this.state = Gauge.builder(PREFIX + "state", state)
                .tags(all)
                .description("Current circuit breaker state (0=CLOSED, 1=OPEN, 2=HALF_OPEN; "
                        + "NaN while no exporter session holds the breaker)")
                .register(registry);
        this.failures = Counter.builder(PREFIX + "failures")
                .tags(all)
                .description("Total number of recorded failures")
                .register(registry);
        this.callsSuccess = calls(all, "success");
        this.callsFailure = calls(all, "failure");
        this.callsRejected = calls(all, "rejected");
        this.closedToOpen = transitions(all, CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN);
        this.openToHalfOpen = transitions(all, CircuitBreaker.State.OPEN, CircuitBreaker.State.HALF_OPEN);
        this.halfOpenToClosed = transitions(all, CircuitBreaker.State.HALF_OPEN, CircuitBreaker.State.CLOSED);
        this.halfOpenToOpen = transitions(all, CircuitBreaker.State.HALF_OPEN, CircuitBreaker.State.OPEN);
    }

    private Counter calls(Tags tags, String outcome) {
        return Counter.builder(CALLS)
                .tags(tags)
                .tag(TAG_OUTCOME, outcome)
                .description(CALLS_DESCRIPTION)
                .register(registry);
    }

    private Counter transitions(Tags tags, CircuitBreaker.State from, CircuitBreaker.State to) {
        return Counter.builder(TRANSITIONS)
                .tags(tags)
                .tag(TAG_FROM, from.name())
                .tag(TAG_TO, to.name())
                .description(TRANSITIONS_DESCRIPTION)
                .register(registry);
    }

    @Override
    public void onCall(CircuitBreaker.CallOutcome outcome) {
        switch (outcome) {
            case SUCCESS -> callsSuccess.increment();
            case FAILURE -> {
                callsFailure.increment();
                failures.increment();
            }
            case REJECTED -> callsRejected.increment();
        }
    }

    @Override
    public void onTransition(CircuitBreaker.State from, CircuitBreaker.State to) {
        Counter counter = switch (from) {
            case CLOSED -> to == CircuitBreaker.State.OPEN ? closedToOpen : null;
            case OPEN -> to == CircuitBreaker.State.HALF_OPEN ? openToHalfOpen : null;
            case HALF_OPEN -> switch (to) {
                case CLOSED -> halfOpenToClosed;
                case OPEN -> halfOpenToOpen;
                case HALF_OPEN -> null;
            };
        };
        if (counter != null) {
            counter.increment();
        }
    }

    /** Removes these meters from the registry. Idempotent; a meter removed already is skipped. */
    public void remove() {
        for (Meter meter : List.of(state, failures, callsSuccess, callsFailure, callsRejected,
                closedToOpen, openToHalfOpen, halfOpenToClosed, halfOpenToOpen)) {
            registry.remove(meter);
        }
    }
}
