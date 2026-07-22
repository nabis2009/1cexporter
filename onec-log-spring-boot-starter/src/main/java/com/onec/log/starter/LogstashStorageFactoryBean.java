package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.logstash.LogstashStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.manager.StorageFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import com.onec.log.starter.properties.OnecLogLogstashProperties;

/**
 * Factory for creating LogstashStorage instances.
 * <p>
 * Encapsulates settings building logic and provides a clean API
 * for creating storage instances with proper configuration.
 */
public final class LogstashStorageFactoryBean implements StorageFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger(LogstashStorageFactoryBean.class);

    private final OnecLogLogstashProperties config;
    private final ExportMetrics metrics;

    public LogstashStorageFactoryBean(OnecLogLogstashProperties config, ExportMetrics metrics) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.metrics = metrics;
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        if (databaseName.isBlank()) {
            throw new IllegalArgumentException("databaseName must not be blank");
        }

        int nodeCount = config.getNodes().isEmpty() ? 1 : config.getNodes().size();
        LOGGER.info("Creating Logstash storage for database '{}' with {} node(s)", databaseName, nodeCount);

        LogstashStorageSettings settings = buildSettings(databaseName);
        Path cursorFilePath = resolveCursorFilePath(databaseName);
        return new LogstashStorage(settings, cursorFilePath, null, metrics);
    }

    private LogstashStorageSettings buildSettings(String indexName) {
        LogstashStorageSettings settings = new LogstashStorageSettings();
        settings.setIndex(indexName);
        settings.setSeparation(config.getSeparation());
        settings.setMaximumRetries(config.getMaximumRetries());
        settings.setMaxRetryTimeout(Duration.ofSeconds(config.getMaxRetryTimeoutSec()));
        settings.setBatchTimeout(Duration.ofSeconds(config.getBatchTimeoutSec()));
        settings.setRetryBaseDelayMs(config.getRetryBaseDelayMs());
        settings.setCursorRetryAttempts(config.getCursorRetryAttempts());
        settings.setCursorRetryDelayMs(config.getCursorRetryDelayMs());
        settings.setCircuitBreakerFailureThreshold(config.getCircuitBreakerFailureThreshold());
        settings.setCircuitBreakerWaitDurationSec(config.getCircuitBreakerWaitDurationSec());
        settings.setCircuitBreakerPermittedCallsInHalfOpen(config.getCircuitBreakerPermittedCallsInHalfOpen());

        configureNodes(settings);

        return settings;
    }

    private void configureNodes(LogstashStorageSettings settings) {
        List<LogstashNode> configuredNodes = config.getNodes();

        if (!configuredNodes.isEmpty()) {
            for (LogstashNode node : configuredNodes) {
                settings.getNodes().add(node);
            }
            return;
        }

        String url = config.getUrl();
        if (url != null && !url.isBlank()) {
            LogstashNode node = createNodeFromLegacyConfig(url);
            settings.getNodes().add(node);
            return;
        }

        throw new IllegalStateException(
                "Logstash configuration requires at least one node. " +
                "Configure 'onec.log.logstash.nodes' or 'onec.log.logstash.url'");
    }

    private LogstashNode createNodeFromLegacyConfig(String url) {
        LogstashNode node = new LogstashNode();
        node.setHost(url);
        return node;
    }

    private Path resolveCursorFilePath(String databaseName) {
        return StorageNameUtils.resolveCursorFilePath(config.getCursorFilePath(), "logstash", databaseName);
    }
}
