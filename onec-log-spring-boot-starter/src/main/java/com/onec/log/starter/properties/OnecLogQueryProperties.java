package com.onec.log.starter.properties;

import com.onec.log.core.StorageType;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Query API configuration for searching exported event log items.
 */
@Getter
@Setter
@ToString
public class OnecLogQueryProperties {
    /**
     * Preferred storage backend for the Query API.
     * <p>
     * When set, the specified backend is used as the primary query service
     * (if the backend is enabled). Supported values: CLICKHOUSE, ELASTICSEARCH, OPENSEARCH.
     * LOGSTASH and LOKI are not supported because they have no
     * {@link com.onec.log.core.EventLogQueryService} implementation.
     * <p>
     * When not set ({@code null}), the fallback order is:
     * ClickHouse &gt; Elasticsearch &gt; OpenSearch.
     */
    private StorageType preferredStorage;

    @Min(value = 1, message = "circuitBreakerFailureThreshold must be at least 1")
    private int circuitBreakerFailureThreshold = 5;

    @Min(value = 1, message = "circuitBreakerWaitDurationSec must be at least 1")
    private int circuitBreakerWaitDurationSec = 30;

    @Min(value = 1, message = "circuitBreakerPermittedCallsInHalfOpen must be at least 1")
    private int circuitBreakerPermittedCallsInHalfOpen = 2;

    @Min(value = 0, message = "maxExportRecords must be non-negative (0 = unlimited)")
    private int maxExportRecords = 1_000_000;
}
