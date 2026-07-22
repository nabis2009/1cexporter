package com.onec.log.manager;

import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;

/**
 * Legacy storage factory: builds a writer from the static {@link Configuration}, supporting only
 * ClickHouse and Elasticsearch.
 *
 * @deprecated since 2.5.0, scheduled for removal in 3.0. Use
 * {@code com.onec.log.starter.DynamicStorageFactory} (via {@code onec-log-spring-boot-starter} +
 * {@code @EnableOnecLog}) or property-based configuration ({@code OnecLogProperties}). The dynamic factory
 * supports all backends (ClickHouse, Elasticsearch, OpenSearch, Logstash, Loki, Alloy, VictoriaLogs, File),
 * per-exporter isolation via {@code storageQualifier}, and RPO-safe disk spill — none of which this legacy
 * factory provides.
 */
@Deprecated(since = "2.5.0", forRemoval = true)
public class DefaultStorageFactory implements StorageFactory {

    private final Configuration configuration;

    public DefaultStorageFactory(Configuration configuration) {
        this.configuration = Objects.requireNonNull(configuration);
    }

    @Override
    public EventLogWriter createStorage(String dataBaseName) {
        return switch (configuration.getStorageType()) {
            case CLICKHOUSE -> createClickHouseStorage(dataBaseName);
            case ELASTICSEARCH -> createElasticsearchStorage(dataBaseName);
            case NONE -> throw new ConfigurationException(
                    "Storage type NONE means export is disabled. Set a valid storage type in configuration.");
            case PENDING -> throw new ConfigurationException(
                    "Storage type PENDING is a transient state and cannot be used for export.");
            case OPENSEARCH, LOGSTASH, LOKI, ALLOY, VICTORIALOGS, FILE -> throw new ConfigurationException(
                    "Storage type " + configuration.getStorageType() + " is not supported in legacy mode. " +
                    "Use onec-log-spring-boot-starter with @EnableOnecLog for " + configuration.getStorageType() + " support.");
        };
    }

    private EventLogWriter createClickHouseStorage(String dataBaseName) {
        Logger log = LoggerFactory.getLogger(ClickHouseStorage.class);
        String connectionString = ConnectionStringBuilder.buildClickHouseConnectionString(
                configuration.getClickHouseConnectionString(), dataBaseName);
        return ClickHouseStorage.builder(connectionString)
                .logger(log)
                .build();
    }

    private EventLogWriter createElasticsearchStorage(String dataBaseName) {
        if (configuration.getElasticSearchNodes().isEmpty()) {
            throw new ConfigurationException("ElasticSearch nodes not configured");
        }

        Logger log = LoggerFactory.getLogger(ElasticSearchStorage.class);
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.setIndex(dataBaseName);
        settings.setSeparation(configuration.getElasticSearchSeparation());
        settings.setMaximumRetries(configuration.getElasticSearchMaximumRetries());
        settings.setMaxRetryTimeout(Duration.ofSeconds(configuration.getElasticSearchMaxRetryTimeoutSec()));
        settings.getNodes().addAll(configuration.getElasticSearchNodes());
        return new ElasticSearchStorage(settings, log, null);
    }
}
