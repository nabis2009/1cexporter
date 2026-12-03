package com.onec.log.starter.properties;

import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.starter.validation.NodeAwareStorageConfig;
import com.onec.log.starter.validation.ValidStorageConfig;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Logstash TCP input storage configuration.
 *
 * <p>No credentials here on purpose: the Logstash TCP input offers no authentication, so this class
 * has no password or API-key fields to protect. The previous wording was copied from an
 * HTTP-input-era class and described neither the transport nor the fields.
 */
@Getter
@Setter
@ToString
// schemes: "tcp" covers the documented host:port form (and tcp://host:port); "http"/"https" are kept
// deliberately for backward compatibility — before 2.8 the default {http, https} made the scheme-prefixed
// form the ONLY one that passed validation, so live configurations are written that way. Do not "clean
// up" the http/https entries. optionalPort: LogstashNode falls back to DEFAULT_PORT = 5044.
@ValidStorageConfig(schemes = {"tcp", "http", "https"}, optionalPort = true)
public class OnecLogLogstashProperties implements NodeAwareStorageConfig<LogstashNode> {
    /**
     * Whether to enable Logstash storage backend.
     */
    private boolean enabled;

    /**
     * Host for Logstash TCP input connection (e.g., localhost:5044).
     */
    private String url;

    /**
     * Index separation strategy: H (hourly), D (daily), M (monthly), or empty for a single
     * {@code <index>-all} index. Empty is the recommended default for archival 1C event logs:
     * hourly separation produces hundreds of tiny indices and causes shard explosion.
     */
    @Pattern(regexp = "^[HDM]?$",
            message = "separation must be one of: H (hourly), D (daily), M (monthly), or empty")
    private String separation = "";

    /**
     * Maximum number of retry attempts for failed operations.
     */
    @Min(value = 0, message = "maximumRetries must be non-negative")
    private int maximumRetries = 3;

    /**
     * Maximum timeout in seconds for retry operations.
     */
    @Min(value = 1, message = "maxRetryTimeoutSec must be at least 1")
    private int maxRetryTimeoutSec = 30;

    /**
     * Timeout in seconds for batch write operations.
     */
    @Min(value = 1, message = "batchTimeoutSec must be at least 1")
    private int batchTimeoutSec = 60;

    /**
     * Path to cursor file directory for storing export position.
     * If not specified, defaults to system temp directory.
     */
    private String cursorFilePath;

    /**
     * List of Logstash TCP input nodes for cluster connection.
     */
    @Getter(AccessLevel.NONE)
    private List<LogstashNode> nodes = new ArrayList<>();

    @Min(value = 0, message = "retryBaseDelayMs must be non-negative")
    private long retryBaseDelayMs = 1000;

    @Min(value = 0, message = "cursorRetryAttempts must be non-negative")
    private int cursorRetryAttempts = 2;

    @Min(value = 0, message = "cursorRetryDelayMs must be non-negative")
    private long cursorRetryDelayMs = 500;

    @Min(value = 1, message = "circuitBreakerFailureThreshold must be at least 1")
    private int circuitBreakerFailureThreshold = 5;

    @Min(value = 1, message = "circuitBreakerWaitDurationSec must be at least 1")
    private int circuitBreakerWaitDurationSec = 30;

    @Min(value = 1, message = "circuitBreakerPermittedCallsInHalfOpen must be at least 1")
    private int circuitBreakerPermittedCallsInHalfOpen = 2;

    /**
     * Returns an unmodifiable copy of nodes for thread safety.
     *
     * @return unmodifiable list of nodes, never null
     */
    @Override
    public List<LogstashNode> getNodes() {
        List<LogstashNode> nodeList = this.nodes;
        if (nodeList == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(nodeList));
    }
}
