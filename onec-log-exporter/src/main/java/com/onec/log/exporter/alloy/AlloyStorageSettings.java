package com.onec.log.exporter.alloy;

import com.onec.log.exporter.auth.AbstractStorageSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Configuration settings for Alloy OTLP HTTP storage.
 *
 * <p>Includes connection details, retry behavior,
 * batch timeout, GZIP compression, cursor file configuration,
 * and custom OTLP resource attributes.
 */
@Getter
@Setter
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class AlloyStorageSettings extends AbstractStorageSettings {

    public static final int DEFAULT_BATCH_TIMEOUT_SEC = 30;

    private List<AlloyNode> nodes = new ArrayList<>();

    /**
     * Database name used as OTLP resource attribute ({@code service.namespace}).
     */
    private String databaseName = "";

    /**
     * Whether to enable GZIP compression for OTLP HTTP requests.
     */
    private boolean gzipEnabled = true;

    /**
     * Timeout for batch write operations.
     * Defaults to 60 seconds.
     */
    private Duration batchTimeout = Duration.ofSeconds(DEFAULT_BATCH_TIMEOUT_SEC);

    /**
     * Path to cursor file for storing export position.
     * Used for crash recovery since Alloy does not support key-value cursor storage.
     */
    private String cursorFilePath = "";

    private int cursorRetryAttempts = 2;
    private long cursorRetryDelayMs = 500;

    /**
     * Custom OTLP resource attributes added to every ExportLogsServiceRequest.
     * Common attributes: deployment.environment, host.name, service.version.
     */
    private Map<String, String> resourceAttributes = new HashMap<>();
}
