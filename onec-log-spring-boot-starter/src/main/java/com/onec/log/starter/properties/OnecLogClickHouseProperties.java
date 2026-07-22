package com.onec.log.starter.properties;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onec.log.starter.validation.StorageConfig;
import com.onec.log.starter.validation.ValidStorageConfig;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * ClickHouse storage configuration.
 * Password is protected from exposure in logs and serialization.
 */
@Getter
@Setter
@ToString
@ValidStorageConfig(supportsNodes = false, schemes = "jdbc")
public class OnecLogClickHouseProperties implements StorageConfig {
    /**
     * Whether to enable ClickHouse storage backend.
     */
    private boolean enabled;

    /**
     * JDBC URL for ClickHouse connection (e.g., jdbc:clickhouse://localhost:8123/default).
     */
    private String url;

    /**
     * Username for ClickHouse authentication.
     */
    private String username;

    /**
     * Password for ClickHouse authentication.
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String password;

    /**
     * Maximum number of concurrent write operations to ClickHouse.
     * Limits carrier thread starvation and controls load on ClickHouse.
     */
    @Min(value = 1, message = "maxConcurrentWrites must be at least 1")
    private int maxConcurrentWrites = 20;

    @Min(value = 0, message = "readRetryAttempts must be non-negative")
    private int readRetryAttempts = 3;

    @Min(value = 0, message = "readRetryDelayMs must be non-negative")
    private long readRetryDelayMs = 1000;

    @Min(value = 1, message = "circuitBreakerFailureThreshold must be at least 1")
    private int circuitBreakerFailureThreshold = 5;

    @Min(value = 1, message = "circuitBreakerWaitDurationSec must be at least 1")
    private int circuitBreakerWaitDurationSec = 30;

    @Min(value = 1, message = "circuitBreakerPermittedCallsInHalfOpen must be at least 1")
    private int circuitBreakerPermittedCallsInHalfOpen = 2;

    @Min(value = 1, message = "poolMaxSize must be at least 1")
    private int poolMaxSize = 10;

    @Min(value = 0, message = "poolMinIdle must be non-negative")
    private int poolMinIdle = 2;

    @Min(value = 1000, message = "poolConnectionTimeoutMs must be at least 1000")
    private long poolConnectionTimeoutMs = 30_000;

    @Min(value = 0, message = "poolIdleTimeoutMs must be non-negative")
    private long poolIdleTimeoutMs = 600_000;

    @Min(value = 30000, message = "poolMaxLifetimeMs must be at least 30000")
    private long poolMaxLifetimeMs = 1_800_000;

    @Min(value = 0, message = "poolLeakDetectionThresholdMs must be non-negative")
    private long poolLeakDetectionThresholdMs = 60_000;
}
