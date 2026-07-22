package com.onec.log.starter.properties;

import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Graceful-shutdown timing configuration for the exporter pipeline.
 */
@Getter
@Setter
@ToString
public class OnecLogShutdownProperties {

    @Min(value = 0, message = "gracefulTimeoutSec must be non-negative")
    private int gracefulTimeoutSec = 30;

    @Min(value = 0, message = "forceTimeoutSec must be non-negative")
    private int forceTimeoutSec = 5;
}
