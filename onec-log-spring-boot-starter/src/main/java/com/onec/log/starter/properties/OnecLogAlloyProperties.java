package com.onec.log.starter.properties;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.starter.validation.NodeAwareStorageConfig;
import com.onec.log.starter.validation.ValidStorageConfig;
import jakarta.validation.constraints.Min;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Alloy OTLP HTTP storage configuration.
 * Password and bearer token are protected from exposure in logs and serialization.
 */
@Getter
@Setter
@ToString
@ValidStorageConfig
public class OnecLogAlloyProperties implements NodeAwareStorageConfig<AlloyNode> {

    /**
     * Whether to enable Alloy OTLP HTTP storage backend.
     */
    private boolean enabled;

    /**
     * URL for Alloy OTLP HTTP connection (e.g., http://localhost:4318).
     */
    private String url;

    /**
     * Username for Alloy HTTP Basic authentication.
     */
    private String username;

    /**
     * Password for Alloy HTTP Basic authentication.
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String password;

    /**
     * Bearer token for Alloy authentication.
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String bearerToken;

    /**
     * Whether to enable GZIP compression for OTLP HTTP requests.
     */
    private boolean gzipEnabled = true;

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
     * List of Alloy OTLP HTTP nodes for cluster connection.
     */
    @Getter(AccessLevel.NONE)
    private List<AlloyNode> nodes = new ArrayList<>();

    /**
     * Custom OTLP resource attributes added to every ExportLogsServiceRequest.
     * Common attributes: deployment.environment, host.name, service.version.
     */
    @Getter(AccessLevel.NONE)
    private Map<String, String> resourceAttributes = new HashMap<>();

    /**
     * Returns an unmodifiable copy of resource attributes for thread safety.
     *
     * @return unmodifiable map of resource attributes, never null
     */
    public Map<String, String> getResourceAttributes() {
        Map<String, String> attrs = this.resourceAttributes;
        if (attrs == null) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new HashMap<>(attrs));
    }

    /**
     * Returns an unmodifiable copy of nodes for thread safety.
     *
     * @return unmodifiable list of nodes, never null
     */
    @Override
    public List<AlloyNode> getNodes() {
        List<AlloyNode> nodeList = this.nodes;
        if (nodeList == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(nodeList));
    }
}
