package com.onec.log.starter.properties;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.starter.validation.NodeAwareStorageConfig;
import com.onec.log.starter.validation.ValidStorageConfig;
import jakarta.validation.constraints.Min;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Loki Push API storage configuration.
 * Password and bearer token are protected from exposure in logs and serialization.
 */
@Getter
@Setter
@ToString
@ValidStorageConfig
public class OnecLogLokiProperties implements NodeAwareStorageConfig<LokiNode> {

    /**
     * Whether to enable Loki Push API storage backend.
     */
    private boolean enabled;

    /**
     * URL for Loki Push API connection (e.g., http://localhost:3100).
     */
    private String url;

    /**
     * Username for Loki HTTP Basic authentication.
     */
    private String username;

    /**
     * Password for Loki HTTP Basic authentication.
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String password;

    /**
     * Bearer token for Loki authentication (e.g., Grafana Cloud API key).
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String bearerToken;

    /**
     * Tenant ID for multi-tenant Loki (sent as X-Scope-OrgID header).
     */
    private String tenantId;

    /**
     * Whether to enable gzip compression for Loki Push API requests.
     */
    private boolean gzipEnabled = true;

    /**
     * Whether to use Protobuf + Snappy format instead of JSON + GZIP for Loki Push API.
     * Protobuf + Snappy is significantly faster than JSON + GZIP.
     */
    private boolean protobufEnabled = false;

    /**
     * Path to cursor file directory for storing export position.
     * If not specified, defaults to system temp directory.
     */
    private String cursorFilePath;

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
     * Maximum UTF-8 byte length of a single serialized Loki log line (0 = unlimited).
     */
    @Min(value = 0, message = "maxLineBytes must be non-negative")
    private int maxLineBytes = LokiStorageSettings.DEFAULT_MAX_LINE_BYTES;

    /**
     * Maximum estimated uncompressed payload bytes per Loki HTTP push request (0 = unlimited).
     */
    @Min(value = 0, message = "maxBatchBytes must be non-negative")
    private int maxBatchBytes = LokiStorageSettings.DEFAULT_MAX_BATCH_BYTES;

    /**
     * List of Loki Push API nodes for cluster connection.
     */
    @Getter(AccessLevel.NONE)
    private List<LokiNode> nodes = new ArrayList<>();

    /**
     * Returns an unmodifiable copy of nodes for thread safety.
     *
     * @return unmodifiable list of nodes, never null
     */
    @Override
    public List<LokiNode> getNodes() {
        List<LokiNode> nodeList = this.nodes;
        if (nodeList == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(nodeList));
    }
}
