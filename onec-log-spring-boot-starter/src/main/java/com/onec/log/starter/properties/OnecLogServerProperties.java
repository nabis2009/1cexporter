package com.onec.log.starter.properties;

import com.onec.log.starter.validation.SafePath;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Web-server specific configuration (timeouts, metadata file locations, revival interval).
 */
@Getter
@Setter
@ToString
public class OnecLogServerProperties {

    @Min(value = 1, message = "healthCheckTimeoutSec must be at least 1")
    private int healthCheckTimeoutSec = 5;

    @Min(value = 1, message = "testConnectionTimeoutSec must be at least 1")
    private int testConnectionTimeoutSec = 10;

    @NotBlank(message = "storagesFile must not be blank")
    @SafePath
    private String storagesFile = "storages.json";

    @NotBlank(message = "configFile must not be blank")
    @SafePath
    private String configFile = "config.json";

    @NotBlank(message = "exportersFile must not be blank")
    @SafePath
    private String exportersFile = "exporters.json";

    private boolean trustForwardedHeaders = false;

    @Min(value = 0, message = "exporterRevivalIntervalMs must be >= 0")
    private long exporterRevivalIntervalMs = 60_000;
}
