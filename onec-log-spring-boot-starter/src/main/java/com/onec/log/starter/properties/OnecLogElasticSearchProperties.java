package com.onec.log.starter.properties;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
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
 * Elasticsearch storage configuration.
 * Password is protected from exposure in logs and serialization.
 */
@Getter
@Setter
@ToString
@ValidStorageConfig
public class OnecLogElasticSearchProperties implements NodeAwareStorageConfig<ElasticSearchNode> {
    /**
     * Whether to enable Elasticsearch storage backend.
     */
    private boolean enabled;

    /**
     * URL for Elasticsearch connection (e.g., http://localhost:9200).
     */
    private String url;

    /**
     * Username for Elasticsearch authentication.
     */
    private String username;

    /**
     * Password for Elasticsearch authentication.
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String password;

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
     * List of Elasticsearch nodes for cluster connection.
     */
    @Getter(AccessLevel.NONE)
    private List<ElasticSearchNode> nodes = new ArrayList<>();

    @Min(value = 0, message = "retryBaseDelayMs must be non-negative")
    private long retryBaseDelayMs = 1000;

    @Min(value = 1, message = "circuitBreakerFailureThreshold must be at least 1")
    private int circuitBreakerFailureThreshold = 5;

    @Min(value = 1, message = "circuitBreakerWaitDurationSec must be at least 1")
    private int circuitBreakerWaitDurationSec = 30;

    @Min(value = 1, message = "circuitBreakerPermittedCallsInHalfOpen must be at least 1")
    private int circuitBreakerPermittedCallsInHalfOpen = 2;

    /**
     * Whether to use a deterministic document {@code _id} derived from
     * {@code (fileName, endPosition)} for exactly-once dedup on retry.
     * Default {@code false} (auto-generated id, faster). Set to {@code true} only
     * when retry-time exactly-once dedup is required at the cost of throughput.
     */
    private boolean deterministicIds = false;

    /**
     * Refresh interval applied to the Elasticsearch index template.
     * See {@link com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings}
     * for full semantics and trade-offs.
     */
    @Pattern(regexp = "^(-1|\\d+(ms|s|m|h|d))$",
            message = "refreshInterval must be a positive ES time value (e.g. 30s, 1m) or -1")
    private String refreshInterval = "30s";

    /**
     * Returns an unmodifiable copy of nodes for thread safety.
     *
     * @return unmodifiable list of nodes, never null
     */
    @Override
    public List<ElasticSearchNode> getNodes() {
        List<ElasticSearchNode> nodeList = this.nodes;
        if (nodeList == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(nodeList));
    }
}
