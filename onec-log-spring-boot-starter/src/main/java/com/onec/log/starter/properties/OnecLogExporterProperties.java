package com.onec.log.starter.properties;

import com.onec.log.core.StorageType;
import com.onec.log.starter.validation.RetryPauseBounds;
import com.onec.log.starter.validation.ValidRetryPauseBounds;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.jetbrains.annotations.Nullable;

/**
 * Per-exporter pipeline tunables (concurrency, retries, pause/restart timings).
 */
@Getter
@Setter
@ToString
@ValidRetryPauseBounds
public class OnecLogExporterProperties implements RetryPauseBounds {

    /**
     * Preferred storage backend for the export pipeline (writing events to storage).
     *
     * <p>Distinct from {@code onec.log.query.preferred-storage}, which selects the backend for
     * querying and exporting back to HTTP clients (выгрузка).
     *
     * <p>Supported values: {@code CLICKHOUSE}, {@code ELASTICSEARCH}, {@code OPENSEARCH},
     * {@code LOGSTASH}, {@code LOKI}, {@code ALLOY}, {@code VICTORIALOGS}, {@code FILE}.
     * When unset ({@code null}), or when the requested backend is not enabled, a warning is logged
     * (in the unavailable case) and the starter's {@code @Order} precedence applies. Application
     * overrides via {@code @Bean("exportStorageFactory")} or {@code @Bean @Primary StorageFactory}
     * still take precedence (ADR-0003).
     */
    @Nullable
    private StorageType preferredStorage;

    @Min(value = 1, message = "maxConcurrentExporters must be at least 1")
    @Max(value = 1000, message = "maxConcurrentExporters must not exceed 1000")
    private int maxConcurrentExporters = 3;

    /**
     * Max time (ms) a path may continuously hold a work-admission slot before yielding it so waiting
     * paths get a turn under sustained backlog. 0 disables the periodic yield. Default: 30000.
     */
    @Min(value = 0, message = "busyLeaseMs must not be negative")
    private long busyLeaseMs = 30_000;

    @Min(value = 0, message = "retryAttempts must be non-negative")
    private int retryAttempts = 3;

    @Min(value = 0, message = "retryBaseDelayMs must be non-negative")
    private long retryBaseDelayMs = 1000;

    @Min(value = 20, message = "idlePauseMs must be at least 20")
    private long idlePauseMs = 500;

    @Min(value = 1, message = "restartDelaySec must be at least 1")
    private int restartDelaySec = 5;

    /**
     * Ceiling (s) of the retry pause of a failing exporter. The pause starts at
     * {@link #restartDelaySec} and doubles with every consecutive failure up to this value; equal
     * to {@code restartDelaySec} it disables the growth. Default: 300.
     */
    @Min(value = 1, message = "maxRestartDelaySec must be at least 1")
    private int maxRestartDelaySec = 300;
}
