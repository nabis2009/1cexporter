package com.onec.log.exporter.circuitbreaker;

/**
 * A {@link CircuitBreakerAware} writer that owns its {@link CircuitBreaker} and reports it the way the
 * spill replay needs, by {@link CircuitBreaker#getProbeState()} — stated here once rather than in every
 * storage (issue #112).
 *
 * <p>A separate interface rather than a new method of {@link CircuitBreakerAware}: that one is
 * published, and a writer outside this module implementing it would stop compiling.
 */
public interface CircuitBreakerOwner extends CircuitBreakerAware {

    /**
     * Returns the breaker that guards this writer's calls to the storage.
     *
     * <p>For reading: the writer records the outcomes of its own calls on it, and an outcome recorded
     * from outside would open or close the breaker for calls it never saw.
     *
     * @return the circuit breaker, never null
     */
    CircuitBreaker getCircuitBreaker();

    @Override
    default CircuitBreaker.State getCircuitBreakerState() {
        return getCircuitBreaker().getProbeState();
    }
}
