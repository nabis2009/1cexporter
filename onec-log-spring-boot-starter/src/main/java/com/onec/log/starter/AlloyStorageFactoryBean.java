package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.alloy.AlloyAuthUtils;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.alloy.AlloyStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.manager.StorageFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import com.onec.log.starter.properties.OnecLogAlloyProperties;

/**
 * Factory for creating AlloyStorage instances.
 * <p>
 * Encapsulates settings building logic and provides a clean API
 * for creating storage instances with proper configuration.
 */
public final class AlloyStorageFactoryBean implements StorageFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger(AlloyStorageFactoryBean.class);

    private final OnecLogAlloyProperties config;
    private final ExportMetrics metrics;

    public AlloyStorageFactoryBean(OnecLogAlloyProperties config, ExportMetrics metrics) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.metrics = metrics;
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        if (databaseName.isBlank()) {
            throw new IllegalArgumentException("databaseName must not be blank");
        }

        List<AlloyNode> nodes = config.getNodes();
        int nodeCount = nodes.isEmpty() ? 1 : nodes.size();
        LOGGER.info("Creating Alloy storage for database '{}' with {} node(s)", databaseName, nodeCount);

        AlloyStorageSettings settings = buildSettings(databaseName);
        Path cursorFilePath = resolveCursorFilePath(databaseName);
        return new AlloyStorage(settings, cursorFilePath, null, metrics);
    }

    AlloyStorageSettings buildSettings(String databaseName) {
        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.setDatabaseName(databaseName);
        settings.setGzipEnabled(config.isGzipEnabled());
        settings.setMaximumRetries(config.getMaximumRetries());
        settings.setMaxRetryTimeout(Duration.ofSeconds(config.getMaxRetryTimeoutSec()));
        settings.setBatchTimeout(Duration.ofSeconds(config.getBatchTimeoutSec()));
        settings.setRetryBaseDelayMs(config.getRetryBaseDelayMs());
        settings.setCursorRetryAttempts(config.getCursorRetryAttempts());
        settings.setCursorRetryDelayMs(config.getCursorRetryDelayMs());
        settings.setCircuitBreakerFailureThreshold(config.getCircuitBreakerFailureThreshold());
        settings.setCircuitBreakerWaitDurationSec(config.getCircuitBreakerWaitDurationSec());
        settings.setCircuitBreakerPermittedCallsInHalfOpen(config.getCircuitBreakerPermittedCallsInHalfOpen());

        settings.getResourceAttributes().putAll(config.getResourceAttributes());

        configureNodes(settings);

        return settings;
    }

    private void configureNodes(AlloyStorageSettings settings) {
        List<AlloyNode> resolved = AlloyAuthUtils.resolveNodes(
                config.getNodes(),
                config.getUrl(),
                config.getUsername(),
                config.getPassword(),
                config.getBearerToken()
        );

        if (resolved.isEmpty()) {
            throw new IllegalStateException(
                    "Alloy configuration requires at least one node. " +
                    "Configure 'onec.log.alloy.nodes' or 'onec.log.alloy.url'");
        }

        settings.getNodes().addAll(resolved);
    }

    private Path resolveCursorFilePath(String databaseName) {
        return StorageNameUtils.resolveCursorFilePath(config.getCursorFilePath(), "alloy", databaseName);
    }
}
