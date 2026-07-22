package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.manager.StorageFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import com.onec.log.starter.properties.OnecLogElasticSearchProperties;

/**
 * Factory for creating ElasticSearchStorage instances.
 * <p>
 * Encapsulates settings building logic and provides a clean API
 * for creating storage instances with proper configuration.
 */
public final class ElasticSearchStorageFactoryBean implements StorageFactory {

    private final OnecLogElasticSearchProperties config;
    private final ExportMetrics metrics;

    public ElasticSearchStorageFactoryBean(OnecLogElasticSearchProperties config, ExportMetrics metrics) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.metrics = metrics;
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        if (databaseName.isBlank()) {
            throw new IllegalArgumentException("databaseName must not be blank");
        }

        ElasticSearchStorageSettings settings = buildSettings(databaseName);
        return new ElasticSearchStorage(settings, null, metrics);
    }

    private ElasticSearchStorageSettings buildSettings(String indexName) {
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.setIndex(indexName);
        settings.setSeparation(config.getSeparation());
        settings.setMaximumRetries(config.getMaximumRetries());
        settings.setMaxRetryTimeout(Duration.ofSeconds(config.getMaxRetryTimeoutSec()));
        settings.setRetryBaseDelayMs(config.getRetryBaseDelayMs());
        settings.setCircuitBreakerFailureThreshold(config.getCircuitBreakerFailureThreshold());
        settings.setCircuitBreakerWaitDurationSec(config.getCircuitBreakerWaitDurationSec());
        settings.setCircuitBreakerPermittedCallsInHalfOpen(config.getCircuitBreakerPermittedCallsInHalfOpen());

        configureNodes(settings, config);

        return settings;
    }

    /**
     * Builds Elasticsearch settings for the Query API using a wildcard-compatible index prefix.
     *
     * <p>The Query API needs to search across all rotation-based indices (e.g. {@code event-log-2024010110},
     * {@code event-log-20240101}, {@code event-log-202401}), so it uses a common prefix
     * ({@code "event-log"}) that the query service expands to a wildcard pattern like
     * {@code event-log-*}.
     *
     * @param config Elasticsearch configuration properties
     * @return settings configured with nodes, timeouts, and a wildcard-compatible index prefix
     */
    public static ElasticSearchStorageSettings buildQuerySettings(OnecLogElasticSearchProperties config) {
        Objects.requireNonNull(config, "config must not be null");

        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.setIndex("event-log");
        settings.setSeparation(config.getSeparation());
        settings.setMaximumRetries(config.getMaximumRetries());
        settings.setMaxRetryTimeout(Duration.ofSeconds(config.getMaxRetryTimeoutSec()));
        settings.setRetryBaseDelayMs(config.getRetryBaseDelayMs());
        settings.setCircuitBreakerFailureThreshold(config.getCircuitBreakerFailureThreshold());
        settings.setCircuitBreakerWaitDurationSec(config.getCircuitBreakerWaitDurationSec());
        settings.setCircuitBreakerPermittedCallsInHalfOpen(config.getCircuitBreakerPermittedCallsInHalfOpen());

        configureNodes(settings, config);

        return settings;
    }

    private static void configureNodes(ElasticSearchStorageSettings settings,
                                       OnecLogElasticSearchProperties config) {
        List<ElasticSearchNode> configuredNodes = config.getNodes();

        if (!configuredNodes.isEmpty()) {
            for (ElasticSearchNode node : configuredNodes) {
                settings.getNodes().add(node);
            }
            return;
        }

        String url = config.getUrl();
        if (url != null && !url.isEmpty()) {
            ElasticSearchNode node = createNodeFromLegacyConfig(url, config);
            settings.getNodes().add(node);
            return;
        }

        throw new IllegalStateException(
                "Elasticsearch configuration requires at least one node. " +
                "Configure 'onec.log.elasticsearch.nodes' or 'onec.log.elasticsearch.url'");
    }

    private static ElasticSearchNode createNodeFromLegacyConfig(String url,
                                                                OnecLogElasticSearchProperties config) {
        ElasticSearchNode node = new ElasticSearchNode();
        node.setHost(url);
        node.setUserName(config.getUsername());
        node.setPassword(config.getPassword());

        String username = config.getUsername();
        if (username != null && !username.isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }

        return node;
    }

}
