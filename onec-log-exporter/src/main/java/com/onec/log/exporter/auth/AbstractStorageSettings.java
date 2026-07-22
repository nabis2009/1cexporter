package com.onec.log.exporter.auth;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;

/**
 * Base class for all storage backend settings.
 *
 * <p>Consolidates retry and circuit breaker configuration fields
 * common to every storage backend.
 */
@Getter
@Setter
@NoArgsConstructor
@ToString
public abstract class AbstractStorageSettings {

    public static final int DEFAULT_MAXIMUM_RETRIES = 2;
    public static final int DEFAULT_MAX_RETRY_TIMEOUT_SEC = 30;

    /**
     * Per-exporter isolation discriminator (see {@code ExporterKey#storageQualifier()}), stable across
     * restarts and unique per {@code (infobase path, storageId)} pair. {@code null} when isolation is
     * not applicable. Consumed by backend-specific isolation (cursor id, document {@code _id}, stream
     * labels, resource attributes) to keep several exporters that share a {@code databaseName} distinct.
     */
    private @Nullable String storageQualifier;

    private int maximumRetries = DEFAULT_MAXIMUM_RETRIES;
    private Duration maxRetryTimeout = Duration.ofSeconds(DEFAULT_MAX_RETRY_TIMEOUT_SEC);
    private long retryBaseDelayMs = 1000;
    private int circuitBreakerFailureThreshold = 5;
    private int circuitBreakerWaitDurationSec = 30;
    private int circuitBreakerPermittedCallsInHalfOpen = 2;
}
