package com.onec.log.exporter.circuitbreaker;

/**
 * Implemented by {@link com.onec.log.core.EventLogWriter} backends that expose circuit breaker state.
 *
 * <p>Used by the spill replay mechanism to check whether the storage backend
 * is healthy before attempting to replay spilled batches, replacing fragile
 * MethodHandle-based reflection.
 *
 * <p>If a writer does not implement this interface, the spill replay service
 * assumes the circuit breaker is always {@link CircuitBreaker.State#CLOSED}
 * and will attempt replay unconditionally.
 *
 * @see CircuitBreaker
 */
public interface CircuitBreakerAware {

    /**
     * Returns the state of the storage backend's circuit breaker as a call made now would find it
     * ({@link CircuitBreaker#getProbeState()}): OPEN whose wait has elapsed reads as HALF_OPEN.
     *
     * <p>Not the raw {@link CircuitBreaker#getState()}: the breaker leaves OPEN only on a call, and
     * the spill replay decides whether to call by this state. With the raw state an idle exporter —
     * no fresh writes to make that call — never replayed its buffer again (issue #112).
     *
     * @return the circuit breaker state, never null
     */
    CircuitBreaker.State getCircuitBreakerState();
}
