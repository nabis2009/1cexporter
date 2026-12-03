package com.onec.log.exporter.circuitbreaker;

import java.time.Duration;

public class CircuitBreakerOpenException extends RuntimeException {

    private final String circuitBreakerName;
    private final Duration remainingWaitDuration;

    public CircuitBreakerOpenException(String circuitBreakerName, Duration remainingWaitDuration) {
        this(circuitBreakerName, remainingWaitDuration,
                String.format("CircuitBreaker '%s' is OPEN and does not permit further calls. Wait duration: %s",
                        circuitBreakerName, remainingWaitDuration));
    }

    private CircuitBreakerOpenException(String circuitBreakerName, Duration remainingWaitDuration, String message) {
        super(message);
        this.circuitBreakerName = circuitBreakerName;
        this.remainingWaitDuration = remainingWaitDuration;
    }

    /**
     * The rejection of a call in HALF_OPEN with every trial call taken. The breaker no longer waits there,
     * so {@link #getRemainingWaitDuration} is zero.
     */
    static CircuitBreakerOpenException trialCallsTaken(String circuitBreakerName) {
        return new CircuitBreakerOpenException(circuitBreakerName, Duration.ZERO,
                String.format("CircuitBreaker '%s' is HALF_OPEN and all its trial calls are taken",
                        circuitBreakerName));
    }

    public String getCircuitBreakerName() {
        return circuitBreakerName;
    }

    public Duration getRemainingWaitDuration() {
        return remainingWaitDuration;
    }
}
