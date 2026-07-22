package com.onec.log.starter;

import com.onec.log.core.EventLogQueryService;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.exporter.clickhouse.ClickHouseEventLogQueryService;
import com.onec.log.exporter.elasticsearch.ElasticSearchEventLogQueryService;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.opensearch.OpenSearchEventLogQueryService;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import io.micrometer.core.instrument.MeterRegistry;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import com.onec.log.starter.properties.OnecLogQueryProperties;

/**
 * Auto-configuration for {@link EventLogQueryService} beans.
 *
 * <p>Registers a dedicated query service bean for each enabled storage backend
 * (ClickHouse, Elasticsearch, OpenSearch) and exposes a {@link Primary} bean
 * that selects the preferred or highest-priority available implementation.
 *
 * <p>Selection strategy:
 * <ol>
 *   <li>If {@code onec.log.query.preferred-storage} is set and the corresponding
 *       backend is enabled, that implementation is used.</li>
 *   <li>If the preferred backend is unavailable, a warning is logged and the
 *       fallback order applies.</li>
 *   <li>Fallback order: ClickHouse &gt; Elasticsearch &gt; OpenSearch.</li>
 * </ol>
 *
 * @see OnecLogQueryProperties
 * @see EventLogQueryService
 */
@AutoConfiguration(after = OnecLogAutoConfiguration.class)
@EnableConfigurationProperties(OnecLogProperties.class)
@ConditionalOnProperty(prefix = "onec.log", name = "enabled", havingValue = "true", matchIfMissing = true)
public class QueryServiceAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(QueryServiceAutoConfiguration.class);

    private final OnecLogProperties properties;

    QueryServiceAutoConfiguration(OnecLogProperties properties) {
        this.properties = properties;
    }

    @Bean(name = "clickHouseEventLogQueryService", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "onec.log.clickhouse", name = "enabled", havingValue = "true")
    @ConditionalOnBean(name = "storageExecutorService")
    ClickHouseEventLogQueryService clickHouseEventLogQueryService(
            @Qualifier("storageExecutorService") ExecutorService storageExecutorService,
            Optional<ExportMetrics> metricsOptional) {
        var connectionString = ClickHouseStorageFactoryBean.buildBaseConnectionString(properties.getClickhouse());
        var client = new ClickHouseClient(connectionString);

        var metrics = metricsOptional.orElse(null);
        return new ClickHouseEventLogQueryService(
                client,
                buildQueryCircuitBreaker("clickhouse-query", ExportMetrics.registryOf(metrics)),
                storageExecutorService,
                metrics
        );
    }

    @Bean(name = "elasticSearchEventLogQueryService", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "onec.log.elasticsearch", name = "enabled", havingValue = "true")
    @ConditionalOnBean(name = "storageExecutorService")
    ElasticSearchEventLogQueryService elasticSearchEventLogQueryService(
            @Qualifier("storageExecutorService") ExecutorService storageExecutorService,
            Optional<ExportMetrics> metricsOptional) {
        ElasticSearchStorageSettings settings =
                ElasticSearchStorageFactoryBean.buildQuerySettings(properties.getElasticsearch());

        var metrics = metricsOptional.orElse(null);
        return new ElasticSearchEventLogQueryService(
                settings,
                buildQueryCircuitBreaker("elasticsearch-query", ExportMetrics.registryOf(metrics)),
                metrics,
                storageExecutorService
        );
    }

    @Bean(name = "openSearchEventLogQueryService", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "onec.log.opensearch", name = "enabled", havingValue = "true")
    @ConditionalOnBean(name = "storageExecutorService")
    OpenSearchEventLogQueryService openSearchEventLogQueryService(
            @Qualifier("storageExecutorService") ExecutorService storageExecutorService,
            Optional<ExportMetrics> metricsOptional) {
        OpenSearchStorageSettings settings =
                OpenSearchStorageFactoryBean.buildQuerySettings(properties.getOpensearch());

        var metrics = metricsOptional.orElse(null);
        return new OpenSearchEventLogQueryService(
                settings,
                buildQueryCircuitBreaker("opensearch-query", ExportMetrics.registryOf(metrics)),
                metrics,
                storageExecutorService
        );
    }

    // destroyMethod="" — this bean delegates to one of the per-backend beans
    // which have their own destroyMethod="close"; avoid double-close
    @Bean(destroyMethod = "")
    @Primary
    @ConditionalOnBean(EventLogQueryService.class)
    EventLogQueryService primaryEventLogQueryService(
            ObjectProvider<ClickHouseEventLogQueryService> clickHouseProvider,
            ObjectProvider<ElasticSearchEventLogQueryService> elasticSearchProvider,
            ObjectProvider<OpenSearchEventLogQueryService> openSearchProvider) {
        var preferredStorage = properties.getQuery().getPreferredStorage();

        if (preferredStorage != null) {
            var preferred = findByStorageType(preferredStorage, clickHouseProvider, elasticSearchProvider, openSearchProvider);
            if (preferred != null) {
                log.info("Query API: using preferred storage backend: {}", preferredStorage);
                return preferred;
            }
            log.warn("Query API: preferred storage {} is not available, falling back to default order", preferredStorage);
        }

        var clickHouse = clickHouseProvider.getIfAvailable();
        if (clickHouse != null) {
            log.info("Query API: using ClickHouse (fallback order)");
            return clickHouse;
        }

        var elasticSearch = elasticSearchProvider.getIfAvailable();
        if (elasticSearch != null) {
            log.info("Query API: using Elasticsearch (fallback order)");
            return elasticSearch;
        }

        var openSearch = openSearchProvider.getIfAvailable();
        if (openSearch != null) {
            log.info("Query API: using OpenSearch (fallback order)");
            return openSearch;
        }

        throw new IllegalStateException(
                "Query API: @ConditionalOnBean matched but no EventLogQueryService implementation found");
    }

    private CircuitBreaker buildQueryCircuitBreaker(String name, @Nullable MeterRegistry meterRegistry) {
        var queryConfig = properties.getQuery();
        return CircuitBreaker.builder(name)
                .failureThreshold(queryConfig.getCircuitBreakerFailureThreshold())
                .waitDurationInOpenState(Duration.ofSeconds(queryConfig.getCircuitBreakerWaitDurationSec()))
                .permittedCallsInHalfOpen(queryConfig.getCircuitBreakerPermittedCallsInHalfOpen())
                .meterRegistry(meterRegistry)
                .build();
    }

    private static EventLogQueryService findByStorageType(
            StorageType storageType,
            ObjectProvider<ClickHouseEventLogQueryService> clickHouseProvider,
            ObjectProvider<ElasticSearchEventLogQueryService> elasticSearchProvider,
            ObjectProvider<OpenSearchEventLogQueryService> openSearchProvider) {
        return switch (storageType) {
            case CLICKHOUSE -> clickHouseProvider.getIfAvailable();
            case ELASTICSEARCH -> elasticSearchProvider.getIfAvailable();
            case OPENSEARCH -> openSearchProvider.getIfAvailable();
            case PENDING, NONE, LOGSTASH, LOKI, ALLOY, VICTORIALOGS, FILE -> {
                log.warn("Query API: storage type {} does not support querying", storageType);
                yield null;
            }
        };
    }
}
