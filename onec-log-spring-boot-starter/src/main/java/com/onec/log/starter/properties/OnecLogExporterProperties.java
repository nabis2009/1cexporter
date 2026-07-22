package com.onec.log.starter.properties;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Per-exporter pipeline tunables (concurrency, retries, pause/restart timings).
 */
@Getter
@Setter
@ToString
public class OnecLogExporterProperties {

    @Min(value = 1, message = "maxConcurrentExporters must be at least 1")
    @Max(value = 1000, message = "maxConcurrentExporters must not exceed 1000")
    private int maxConcurrentExporters = 3;

    @Min(value = 0, message = "retryAttempts must be non-negative")
    private int retryAttempts = 3;

    @Min(value = 0, message = "retryBaseDelayMs must be non-negative")
    private long retryBaseDelayMs = 1000;

    @Min(value = 20, message = "idlePauseMs must be at least 20")
    private long idlePauseMs = 500;

    @Min(value = 1, message = "restartDelaySec must be at least 1")
    private int restartDelaySec = 5;
}
