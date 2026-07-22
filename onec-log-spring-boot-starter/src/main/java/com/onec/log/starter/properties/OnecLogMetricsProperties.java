package com.onec.log.starter.properties;

import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Metrics and observability configuration.
 */
@Getter
@Setter
@ToString
public class OnecLogMetricsProperties {
    /**
     * Maximum number of distinct exporter names tracked with dedicated tags.
     * Additional exporters beyond this limit are aggregated under the special
     * "_overflow" tag to bound Prometheus cardinality.
     */
    @Min(value = 1, message = "maxTrackedExporters must be >= 1")
    private int maxTrackedExporters = 50;
}
