package com.onec.log.starter.properties;

import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Event-log converter configuration (reference resolution timeouts, etc.).
 */
@Getter
@Setter
@ToString
public class OnecLogConverterProperties {

    @Min(value = 1, message = "referenceResolutionTimeoutSec must be at least 1")
    private long referenceResolutionTimeoutSec = 5;
}
