package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.loki.CompressionType;
import com.onec.log.exporter.loki.LokiAuthUtils;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.exporter.loki.PayloadFormat;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.manager.StorageFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import com.onec.log.starter.properties.OnecLogLokiProperties;

/**
 * Factory for creating LokiStorage instances.
 * <p>
 * Encapsulates settings building logic and provides a clean API
 * for creating storage instances with proper configuration.
 */
public final class LokiStorageFactoryBean implements StorageFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger(LokiStorageFactoryBean.class);

    private final OnecLogLokiProperties config;
    private final ExportMetrics metrics;

    public LokiStorageFactoryBean(OnecLogLokiProperties config, ExportMetrics metrics) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.metrics = metrics;
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        if (databaseName.isBlank()) {
            throw new IllegalArgumentException("databaseName must not be blank");
        }

        List<LokiNode> nodes = config.getNodes();
        int nodeCount = (nodes == null || nodes.isEmpty()) ? 1 : nodes.size();
        LOGGER.info("Creating Loki storage for database '{}' with {} node(s)", databaseName, nodeCount);

        LokiStorageSettings settings = buildSettings(databaseName);
        Path cursorFilePath = resolveCursorFilePath(databaseName);
        return new LokiStorage(settings, cursorFilePath, null, metrics);
    }

    LokiStorageSettings buildSettings(String databaseName) {
        LokiStorageSettings settings = new LokiStorageSettings();
        settings.setDatabaseName(databaseName);
        String tenantId = config.getTenantId();
        settings.setTenantId(tenantId != null ? tenantId : "");
        if (config.isProtobufEnabled()) {
            settings.setPayloadFormat(PayloadFormat.PROTOBUF);
            settings.setCompressionType(CompressionType.SNAPPY);
        } else {
            settings.setCompressionType(config.isGzipEnabled() ? CompressionType.GZIP : CompressionType.NONE);
        }
        settings.setMaximumRetries(config.getMaximumRetries());
        settings.setMaxRetryTimeout(Duration.ofSeconds(config.getMaxRetryTimeoutSec()));
        settings.setBatchTimeout(Duration.ofSeconds(config.getBatchTimeoutSec()));
        settings.setRetryBaseDelayMs(config.getRetryBaseDelayMs());
        settings.setCursorRetryAttempts(config.getCursorRetryAttempts());
        settings.setCursorRetryDelayMs(config.getCursorRetryDelayMs());
        settings.setCircuitBreakerFailureThreshold(config.getCircuitBreakerFailureThreshold());
        settings.setCircuitBreakerWaitDurationSec(config.getCircuitBreakerWaitDurationSec());
        settings.setCircuitBreakerPermittedCallsInHalfOpen(config.getCircuitBreakerPermittedCallsInHalfOpen());
        settings.setMaxLineBytes(config.getMaxLineBytes());
        settings.setMaxBatchBytes(config.getMaxBatchBytes());

        configureNodes(settings);

        return settings;
    }

    private void configureNodes(LokiStorageSettings settings) {
        List<LokiNode> resolved = LokiAuthUtils.resolveNodes(
                config.getNodes(),
                config.getUrl(),
                config.getUsername(),
                config.getPassword(),
                config.getBearerToken(),
                config.getTenantId()
        );

        if (resolved.isEmpty()) {
            throw new IllegalStateException(
                    "Loki configuration requires at least one node. " +
                    "Configure 'onec.log.loki.nodes' or 'onec.log.loki.url'");
        }

        settings.getNodes().addAll(resolved);
    }

    private Path resolveCursorFilePath(String databaseName) {
        return StorageNameUtils.resolveCursorFilePath(config.getCursorFilePath(), "loki", databaseName);
    }
}
