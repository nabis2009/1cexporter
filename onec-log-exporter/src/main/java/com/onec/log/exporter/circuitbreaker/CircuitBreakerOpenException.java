package com.onec.log.exporter.circuitbreaker;

import java.time.Duration;

public class CircuitBreakerOpenException extends RuntimeException {

    private final String circuitBreakerName;
    private final Duration remainingWaitDuration;

    public CircuitBreakerOpenException(String circuitBreakerName, Duration remainingWaitDuration) {
        super(String.format("CircuitBreaker '%s' is OPEN and does not permit further calls. Wait duration: %s",
                circuitBreakerName, remainingWaitDuration));
        this.circuitBreakerName = circuitBreakerName;
        this.remainingWaitDuration = remainingWaitDuration;
    }

    public String getCircuitBreakerName() {
        return circuitBreakerName;
    }

    public Duration getRemainingWaitDuration() {
        return remainingWaitDuration;
    }
}
