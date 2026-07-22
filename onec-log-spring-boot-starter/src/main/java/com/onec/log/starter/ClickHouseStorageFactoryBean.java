package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.manager.StorageFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import com.onec.log.starter.properties.OnecLogClickHouseProperties;

/**
 * Factory for creating ClickHouseStorage instances.
 * <p>
 * Encapsulates connection string building logic and provides a clean API
 * for creating storage instances with proper configuration.
 */
public final class ClickHouseStorageFactoryBean implements StorageFactory {

    private final OnecLogClickHouseProperties config;
    private final ExportMetrics metrics;
    private final ExecutorService executorService;

    public ClickHouseStorageFactoryBean(OnecLogClickHouseProperties config,
                                        ExportMetrics metrics,
                                        ExecutorService executorService) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.metrics = metrics;
        this.executorService = Objects.requireNonNull(executorService, "executorService must not be null");
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        ClickHouseClient.validateDatabaseName(databaseName);

        String connectionString = buildConnectionString(databaseName);

        return ClickHouseStorage.builder(connectionString)
                .metrics(metrics)
                .maxConcurrentWrites(config.getMaxConcurrentWrites())
                .executorService(executorService)
                .failureThreshold(config.getCircuitBreakerFailureThreshold())
                .waitDuration(Duration.ofSeconds(config.getCircuitBreakerWaitDurationSec()))
                .permittedCallsInHalfOpen(config.getCircuitBreakerPermittedCallsInHalfOpen())
                .readRetryAttempts(config.getReadRetryAttempts())
                .readRetryDelayMs(config.getReadRetryDelayMs())
                .poolSettings(new ClickHouseClient.PoolSettings(
                        config.getPoolMaxSize(),
                        config.getPoolMinIdle(),
                        config.getPoolConnectionTimeoutMs(),
                        config.getPoolIdleTimeoutMs(),
                        config.getPoolMaxLifetimeMs(),
                        config.getPoolLeakDetectionThresholdMs()))
                .build();
    }

    String buildConnectionString(String databaseName) {
        String base = buildBaseConnectionString(config);
        if (ClickHouseClient.hasDatabaseInUrl(config.getUrl())) {
            return base;
        }
        return base + "Database=" + databaseName + ";";
    }

    static String buildBaseConnectionString(OnecLogClickHouseProperties config) {
        return buildBaseConnectionString(config.getUrl(), config.getUsername(), config.getPassword());
    }

    static String buildBaseConnectionString(String url, String username, String password) {
        StringBuilder sb = new StringBuilder();

        if (url != null && !url.isEmpty()) {
            sb.append(url);
            if (!url.endsWith(";")) {
                sb.append(";");
            }
        }

        appendParam(sb, "User", username);
        appendParam(sb, "Password", password);

        return sb.toString();
    }

    private static void appendParam(StringBuilder sb, String key, String value) {
        if (value != null && !value.isEmpty()) {
            sb.append(key).append("=").append(escapeConnectionStringValue(value)).append(";");
        }
    }

    static String escapeConnectionStringValue(String value) {
        if (value.indexOf(';') < 0 && value.indexOf('=') < 0 && value.indexOf('\\') < 0) {
            return value;
        }
        return value.replace("\\", "\\\\").replace(";", "\\;").replace("=", "\\=");
    }
}
