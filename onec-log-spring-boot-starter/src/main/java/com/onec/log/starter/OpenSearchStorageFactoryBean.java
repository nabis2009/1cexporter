package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import com.onec.log.manager.StorageFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import com.onec.log.starter.properties.OnecLogOpenSearchProperties;

/**
 * Factory for creating OpenSearchStorage instances.
 * <p>
 * Encapsulates settings building logic and provides a clean API
 * for creating storage instances with proper configuration.
 */
public final class OpenSearchStorageFactoryBean implements StorageFactory {

    private final OnecLogOpenSearchProperties config;
    private final ExportMetrics metrics;

    public OpenSearchStorageFactoryBean(OnecLogOpenSearchProperties config, ExportMetrics metrics) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.metrics = metrics;
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        if (databaseName.isBlank()) {
            throw new IllegalArgumentException("databaseName must not be blank");
        }

        OpenSearchStorageSettings settings = buildSettings(databaseName);
        return new OpenSearchStorage(settings, null, metrics);
    }

    private OpenSearchStorageSettings buildSettings(String indexName) {
        OpenSearchStorageSettings settings = new OpenSearchStorageSettings();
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
     * Builds OpenSearch settings for the Query API using a wildcard-compatible index prefix.
     *
     * <p>The Query API needs to search across all rotation-based indices (e.g. {@code event-log-2024010110},
     * {@code event-log-20240101}, {@code event-log-202401}), so it uses a common prefix
     * ({@code "event-log"}) that the query service expands to a wildcard pattern like
     * {@code event-log-*}.
     *
     * @param config OpenSearch configuration properties
     * @return settings configured with nodes, timeouts, and a wildcard-compatible index prefix
     */
    public static OpenSearchStorageSettings buildQuerySettings(OnecLogOpenSearchProperties config) {
        Objects.requireNonNull(config, "config must not be null");

        OpenSearchStorageSettings settings = new OpenSearchStorageSettings();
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

    private static void configureNodes(OpenSearchStorageSettings settings,
                                       OnecLogOpenSearchProperties config) {
        List<OpenSearchNode> configuredNodes = config.getNodes();

        if (!configuredNodes.isEmpty()) {
            for (OpenSearchNode node : configuredNodes) {
                settings.getNodes().add(node);
            }
            return;
        }

        String url = config.getUrl();
        if (url != null && !url.isEmpty()) {
            OpenSearchNode node = createNodeFromLegacyConfig(url, config);
            settings.getNodes().add(node);
            return;
        }

        throw new IllegalStateException(
                "OpenSearch configuration requires at least one node. " +
                "Configure 'onec.log.opensearch.nodes' or 'onec.log.opensearch.url'");
    }

    private static OpenSearchNode createNodeFromLegacyConfig(String url,
                                                              OnecLogOpenSearchProperties config) {
        OpenSearchNode node = new OpenSearchNode();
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
