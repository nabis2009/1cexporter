package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.victorialogs.VictoriaLogsAuthUtils;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorage;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorageSettings;
import com.onec.log.manager.StorageFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import com.onec.log.starter.properties.OnecLogVictoriaLogsProperties;

/**
 * Factory for creating VictoriaLogsStorage instances.
 * <p>
 * Encapsulates settings building logic and provides a clean API
 * for creating storage instances with proper configuration.
 */
public final class VictoriaLogsStorageFactoryBean implements StorageFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger(VictoriaLogsStorageFactoryBean.class);

    private final OnecLogVictoriaLogsProperties config;
    private final ExportMetrics metrics;

    public VictoriaLogsStorageFactoryBean(OnecLogVictoriaLogsProperties config, ExportMetrics metrics) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.metrics = metrics;
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        if (databaseName.isBlank()) {
            throw new IllegalArgumentException("databaseName must not be blank");
        }

        List<VictoriaLogsNode> nodes = config.getNodes();
        int nodeCount = (nodes == null || nodes.isEmpty()) ? 1 : nodes.size();
        LOGGER.info("Creating VictoriaLogs storage for database '{}' with {} node(s)", databaseName, nodeCount);

        VictoriaLogsStorageSettings settings = buildSettings(databaseName);
        Path cursorFilePath = resolveCursorFilePath(databaseName);
        return new VictoriaLogsStorage(settings, cursorFilePath, null, metrics);
    }

    VictoriaLogsStorageSettings buildSettings(String databaseName) {
        VictoriaLogsStorageSettings settings = new VictoriaLogsStorageSettings();
        settings.setDatabaseName(databaseName);

        String accountId = config.getAccountId();
        settings.setAccountId(accountId != null ? accountId : "");
        String projectId = config.getProjectId();
        settings.setProjectId(projectId != null ? projectId : "");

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

        configureNodes(settings);

        return settings;
    }

    private void configureNodes(VictoriaLogsStorageSettings settings) {
        List<VictoriaLogsNode> resolved = VictoriaLogsAuthUtils.resolveNodes(
                config.getNodes(),
                config.getUrl(),
                config.getUsername(),
                config.getPassword(),
                config.getBearerToken(),
                config.getAccountId(),
                config.getProjectId()
        );

        if (resolved.isEmpty()) {
            throw new IllegalStateException(
                    "VictoriaLogs configuration requires at least one node. " +
                    "Configure 'onec.log.victorialogs.nodes' or 'onec.log.victorialogs.url'");
        }

        settings.getNodes().addAll(resolved);
    }

    private Path resolveCursorFilePath(String databaseName) {
        return StorageNameUtils.resolveCursorFilePath(config.getCursorFilePath(), "victorialogs", databaseName);
    }
}
