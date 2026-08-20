package com.onec.log.starter;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.ManagerMetrics;
import com.onec.log.manager.NoneStorageFactory;
import com.onec.log.manager.StorageFactory;
import com.onec.log.parser.reader.ParserMetrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;

/**
 * Auto-configuration for 1C Log Exporter components.
 *
 * <p>This configuration creates all necessary beans for exporting 1C event logs
 * to supported storage backends (ClickHouse, Elasticsearch, OpenSearch, Logstash,
 * Loki, Alloy, VictoriaLogs). Beans are conditionally registered based on the presence of
 * required classes and configuration properties.
 *
 * <p>Key beans created:
 * <ul>
 *   <li>{@link Configuration} - exporter settings from application properties</li>
 *   <li>{@link StorageFactory} - factory for creating storage backends</li>
 *   <li>{@link ExportersManager} - lifecycle manager for export processes</li>
 *   <li>{@link ExportMetrics} - Micrometer metrics (when MeterRegistry available)</li>
 * </ul>
 *
 * <p>Imported by {@link OnecLogAutoConfiguration} via {@code @Import}; not a standalone
 * auto-configuration class.
 *
 * @see OnecLogProperties
 * @see ExportersManager
 */
@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
@ConditionalOnClass(ExportersManager.class)
public class ExportersManagerAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ExportersManagerAutoConfiguration.class);

    // Export precedence when several backends are enabled and none of them is @Primary. Step 10 leaves
    // room to insert a backend without renumbering. Mirrors the fallback order of the query service
    // (ClickHouse > Elasticsearch > OpenSearch), extended to the write-only backends.
    private static final int ORDER_CLICKHOUSE = 0;
    private static final int ORDER_ELASTICSEARCH = 10;
    private static final int ORDER_OPENSEARCH = 20;
    private static final int ORDER_LOGSTASH = 30;
    private static final int ORDER_LOKI = 40;
    private static final int ORDER_ALLOY = 50;
    private static final int ORDER_VICTORIALOGS = 60;
    private static final int ORDER_FILE = 70;

    private final OnecLogProperties properties;
    private final AtomicReference<ExecutorService> storageExecutor = new AtomicReference<>();

    public ExportersManagerAutoConfiguration(OnecLogProperties properties) {
        this.properties = properties;
    }

    /**
     * Creates the exporter configuration from application properties.
     *
     * @return configuration populated from {@link OnecLogProperties}
     */
    @Bean
    @ConditionalOnMissingBean
    Configuration onecLogConfiguration() {
        Configuration config = new Configuration();
        config.setEnabled(properties.isEnabled());
        config.setClstFolders(properties.getClstFolders());
        config.setPortion(properties.getPortion());
        config.setWritingMaxDop(properties.getWritingMaxDop());
        config.setCollectedFactor(properties.getCollectedFactor());
        config.setLoadArchive(properties.isLoadArchive());
        config.setReadingTimeout(properties.getReadingTimeout());
        config.setRotationDrainTimeoutMs(properties.getRotationDrainTimeoutMs());
        config.setTimeZone(properties.getTimeZone());
        config.setSkipEventsBeforeDate(properties.getSkipEventsBeforeDate());
        config.setShutdownGracefulTimeoutSec(properties.getShutdown().getGracefulTimeoutSec());
        config.setShutdownForceTimeoutSec(properties.getShutdown().getForceTimeoutSec());
        config.setRestartDelaySec(properties.getExporter().getRestartDelaySec());
        config.setRetryAttempts(properties.getExporter().getRetryAttempts());
        config.setRetryBaseDelayMs(properties.getExporter().getRetryBaseDelayMs());
        config.setIdlePauseMs(properties.getExporter().getIdlePauseMs());
        config.setMaxConcurrentExporters(properties.getExporter().getMaxConcurrentExporters());
        config.setBusyLeaseMs(properties.getExporter().getBusyLeaseMs());
        config.setReferenceResolutionTimeoutSec(properties.getConverter().getReferenceResolutionTimeoutSec());
        return config;
    }

    @Bean
    @ConditionalOnMissingBean
    EventPresentationMapper eventPresentationMapper() {
        return new EventPresentationMapper();
    }

    /**
     * Creates a virtual thread executor for storage I/O operations.
     *
     * <p>Uses Java 21+ virtual threads for efficient handling of blocking I/O
     * without consuming platform threads. Shutdown is handled via {@link PreDestroy}.
     *
     * @return virtual thread executor for storage operations
     */
    @Bean(name = "storageExecutorService", destroyMethod = "")
    @ConditionalOnMissingBean(name = "storageExecutorService")
    ExecutorService storageExecutorService() {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        this.storageExecutor.set(executor);
        return executor;
    }

    @PreDestroy
    public void shutdownStorageExecutor() {
        ExecutorService executor = this.storageExecutor.get();
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            int gracefulTimeout = properties.getShutdown().getGracefulTimeoutSec();
            int forceTimeout = properties.getShutdown().getForceTimeoutSec();
            if (!executor.awaitTermination(gracefulTimeout, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(forceTimeout, TimeUnit.SECONDS)) {
                    log.warn("Storage executor did not terminate");
                }
            }
        } catch (InterruptedException _) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Creates export metrics for monitoring via Micrometer.
     *
     * <p>Only created when a {@link MeterRegistry} bean is available.
     * Requires {@link OnecLogAutoConfiguration} to be ordered after
     * {@code CompositeMeterRegistryAutoConfiguration} so that
     * {@code @ConditionalOnBean} finds the registry bean definition.
     *
     * @param registry the Micrometer registry for metric registration
     * @return export metrics instance
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(MeterRegistry.class)
    ExportMetrics exportMetrics(MeterRegistry registry) {
        Integer limit = properties.getMetricsMaxTrackedExporters();
        if (limit == null || limit <= 0) {
            return new ExportMetrics(registry);
        }
        return new ExportMetrics(registry, limit);
    }

    /**
     * Creates parser metrics for LGP/LGF instrumentation via Micrometer.
     *
     * <p>Only created when a {@link MeterRegistry} bean is available.
     *
     * @param registry the Micrometer registry for metric registration
     * @return parser metrics instance
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(MeterRegistry.class)
    ParserMetrics parserMetrics(MeterRegistry registry) {
        return new MicrometerParserMetrics(registry);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(MeterRegistry.class)
    ConverterMetrics converterMetrics(MeterRegistry registry) {
        return new MicrometerConverterMetrics(registry);
    }

    /**
     * Creates a ClickHouse storage factory when ClickHouse is enabled.
     *
     * <p>Enabled via {@code onec.log.clickhouse.enabled=true}.
     * Marked as {@code @Primary} to resolve ambiguity when both ClickHouse
     * and Elasticsearch are enabled simultaneously.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @param storageExecutorService executor for storage I/O operations
     * @return factory for creating ClickHouse storage instances
     */
    @Bean
    @Primary
    @ConditionalOnMissingBean(name = "clickHouseStorageFactory")
    @Order(ORDER_CLICKHOUSE)
    @ConditionalOnProperty(prefix = "onec.log.clickhouse", name = "enabled", havingValue = "true")
    StorageFactory clickHouseStorageFactory(Optional<ExportMetrics> metricsOptional,
                                                   @Qualifier("storageExecutorService") ExecutorService storageExecutorService) {
        return new ClickHouseStorageFactoryBean(
                properties.getClickhouse(),
                metricsOptional.orElse(null),
                storageExecutorService
        );
    }

    /**
     * Creates an Elasticsearch storage factory when Elasticsearch is enabled.
     *
     * <p>Enabled via {@code onec.log.elasticsearch.enabled=true}.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @return factory for creating Elasticsearch storage instances
     */
    @Bean
    @ConditionalOnMissingBean(name = "elasticSearchStorageFactory")
    @Order(ORDER_ELASTICSEARCH)
    @ConditionalOnProperty(prefix = "onec.log.elasticsearch", name = "enabled", havingValue = "true")
    StorageFactory elasticSearchStorageFactory(Optional<ExportMetrics> metricsOptional) {
        return new ElasticSearchStorageFactoryBean(
                properties.getElasticsearch(),
                metricsOptional.orElse(null)
        );
    }

    /**
     * Creates an OpenSearch storage factory when OpenSearch is enabled.
     *
     * <p>Enabled via {@code onec.log.opensearch.enabled=true}.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @return factory for creating OpenSearch storage instances
     */
    @Bean
    @ConditionalOnMissingBean(name = "openSearchStorageFactory")
    @Order(ORDER_OPENSEARCH)
    @ConditionalOnProperty(prefix = "onec.log.opensearch", name = "enabled", havingValue = "true")
    StorageFactory openSearchStorageFactory(Optional<ExportMetrics> metricsOptional) {
        return new OpenSearchStorageFactoryBean(
                properties.getOpensearch(),
                metricsOptional.orElse(null)
        );
    }

    /**
     * Creates a Logstash storage factory when Logstash is enabled.
     *
     * <p>Enabled via {@code onec.log.logstash.enabled=true}.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @return factory for creating Logstash storage instances
     */
    @Bean
    @ConditionalOnMissingBean(name = "logstashStorageFactory")
    @Order(ORDER_LOGSTASH)
    @ConditionalOnProperty(prefix = "onec.log.logstash", name = "enabled", havingValue = "true")
    StorageFactory logstashStorageFactory(Optional<ExportMetrics> metricsOptional) {
        return new LogstashStorageFactoryBean(
                properties.getLogstash(),
                metricsOptional.orElse(null)
        );
    }

    /**
     * Creates a Loki Push API storage factory when Loki is enabled.
     *
     * <p>Enabled via {@code onec.log.loki.enabled=true}. Supports both
     * multi-node configuration via {@code onec.log.loki.nodes} and legacy
     * single-node configuration via {@code onec.log.loki.url}.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @return factory for creating Loki storage instances
     */
    @Bean
    @ConditionalOnMissingBean(name = "lokiStorageFactory")
    @Order(ORDER_LOKI)
    @ConditionalOnProperty(prefix = "onec.log.loki", name = "enabled", havingValue = "true")
    StorageFactory lokiStorageFactory(Optional<ExportMetrics> metricsOptional) {
        return new LokiStorageFactoryBean(
                properties.getLoki(),
                metricsOptional.orElse(null)
        );
    }

    /**
     * Creates an Alloy OTLP HTTP storage factory when Alloy is enabled.
     *
     * <p>Enabled via {@code onec.log.alloy.enabled=true}. Supports both
     * multi-node configuration via {@code onec.log.alloy.nodes} and legacy
     * single-node configuration via {@code onec.log.alloy.url}.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @return factory for creating Alloy storage instances
     */
    @Bean
    @ConditionalOnMissingBean(name = "alloyStorageFactory")
    @Order(ORDER_ALLOY)
    @ConditionalOnProperty(prefix = "onec.log.alloy", name = "enabled", havingValue = "true")
    StorageFactory alloyStorageFactory(Optional<ExportMetrics> metricsOptional) {
        return new AlloyStorageFactoryBean(
                properties.getAlloy(),
                metricsOptional.orElse(null)
        );
    }

    /**
     * Creates a VictoriaLogs storage factory when VictoriaLogs is enabled.
     *
     * <p>Enabled via {@code onec.log.victorialogs.enabled=true}. Supports both
     * multi-node configuration via {@code onec.log.victorialogs.nodes} and legacy
     * single-node configuration via {@code onec.log.victorialogs.url}.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @return factory for creating VictoriaLogs storage instances
     */
    @Bean
    @ConditionalOnMissingBean(name = "victoriaLogsStorageFactory")
    @Order(ORDER_VICTORIALOGS)
    @ConditionalOnProperty(prefix = "onec.log.victorialogs", name = "enabled", havingValue = "true")
    StorageFactory victoriaLogsStorageFactory(Optional<ExportMetrics> metricsOptional) {
        return new VictoriaLogsStorageFactoryBean(
                properties.getVictorialogs(),
                metricsOptional.orElse(null)
        );
    }

    /**
     * Creates a File storage factory when File export is enabled.
     *
     * <p>Enabled via {@code onec.log.file.enabled=true}.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @return factory for creating File storage instances
     */
    @Bean
    @ConditionalOnMissingBean(name = "fileStorageFactory")
    @Order(ORDER_FILE)
    @ConditionalOnProperty(prefix = "onec.log.file", name = "enabled", havingValue = "true")
    StorageFactory fileStorageFactory() {
        return new FileStorageFactoryBean(properties.getFile());
    }

    /**
     * Creates a dynamic storage factory when no property-based storage is enabled
     * but an {@link ActiveStorageProvider} (e.g. StorageService from server module) is available.
     *
     * <p>This bridges UI-configured storages to the export pipeline, allowing users
     * to configure storage backends via the web UI without setting application properties.
     *
     * @param provider          the active storage configuration provider
     * @param metricsOptional   optional export metrics for monitoring
     * @param storageExecutorService executor for storage I/O operations
     * @return factory that creates storage instances from UI configuration
     */
    @Bean
    @ConditionalOnMissingBean(StorageFactory.class)
    @ConditionalOnBean(ActiveStorageProvider.class)
    StorageFactory dynamicStorageFactory(ActiveStorageProvider provider,
                                         Optional<ExportMetrics> metricsOptional,
                                         @Qualifier("storageExecutorService") ExecutorService storageExecutorService) {
        log.info("No property-based storage configured; using DynamicStorageFactory with ActiveStorageProvider");
        return new DynamicStorageFactory(provider, metricsOptional.orElse(null), storageExecutorService, properties);
    }

    /**
     * Fallback storage factory used when no storage backend is enabled.
     *
     * <p>Created only when no other {@link StorageFactory} bean exists.
     * Throws {@link com.onec.log.core.exception.ConfigurationException} on
     * {@code createStorage()}, signaling that a backend must be configured first.
     *
     * @return fallback factory that rejects storage creation
     */
    @Bean
    @ConditionalOnMissingBean(StorageFactory.class)
    StorageFactory noneStorageFactory() {
        return new NoneStorageFactory();
    }

    /**
     * Creates the main exporters manager that orchestrates all export processes.
     *
     * <p>The manager implements {@link org.springframework.context.SmartLifecycle}
     * for proper startup/shutdown integration with Spring.
     *
     * <p>When spill buffer is enabled ({@code onec.log.spill.enabled=true}), the
     * storage factory is wrapped with a {@link SpillStorageFactoryDecorator} that
     * provides graceful degradation by spilling events to disk when the primary
     * storage is unavailable.
     *
     * <p><strong>Choosing the factory.</strong> {@code @Primary} stays the primary mechanism and
     * {@code @Order} is only a tie-breaker: {@link ObjectProvider#getIfUnique()} returns the single
     * candidate, or the {@code @Primary} one when several match, and {@code null} only when the choice
     * is genuinely ambiguous — which is exactly the ES+OS-without-ClickHouse case that used to fail with
     * {@code NoUniqueBeanDefinitionException}. Resolving by order alone would silently outrank a user
     * factory declared as {@code @Bean @Primary StorageFactory}, the extension point documented in
     * docs/EXTENSION_POINTS.md.
     *
     * <p>Note that {@code getIfUnique()} does not always return {@code null}: with two {@code @Primary}
     * beans of this type Spring throws {@code NoUniqueBeanDefinitionException: more than one 'primary'}
     * before {@code resolveNotUnique} is ever consulted. That exception is deliberately <em>not</em>
     * caught — wrapping this call in a catch-and-fall-back would turn an honest startup failure into a
     * silent pick of ClickHouse.
     *
     * <p>The precedent in {@code QueryServiceAutoConfiguration} (concrete bean types plus a
     * {@code @Primary} aggregator) is deliberately not copied here: an aggregator marked {@code @Primary}
     * would collide with the documented user-declared {@code @Primary} factory and break the extension
     * point outright.
     *
     * @param configuration exporter settings
     * @param storageFactories all storage factory candidates
     * @param metricsOptional optional export metrics for spill monitoring
     * @param converterOptional optional event log converter for DI
     * @return the exporters lifecycle manager
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    ExportersManager exportersManager(Configuration configuration,
                                      ObjectProvider<StorageFactory> storageFactories,
                                      Optional<ExportMetrics> metricsOptional,
                                      Optional<EventLogConverter> converterOptional,
                                      Optional<MeterRegistry> registryOptional,
                                      Optional<ObservationRegistry> observationRegistryOptional,
                                      Optional<ParserMetrics> parserMetricsOptional,
                                      Optional<ConverterMetrics> converterMetricsOptional,
                                      EventPresentationMapper eventPresentationMapper) {
        List<StorageFactory> allStorageFactories = storageFactories.orderedStream().toList();
        StorageFactory primaryFactory = storageFactories.getIfUnique();
        StorageFactory storageFactory = primaryFactory != null
                ? primaryFactory
                : allStorageFactories.stream()
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException(
                                "No StorageFactory bean is available; noneStorageFactory should have been "
                                        + "registered as a fallback"));

        if (allStorageFactories.size() > 1) {
            log.warn("Multiple storage backends enabled ({}); export will use {} (chosen by {}). "
                    + "Disable unused backends to avoid confusion.",
                    allStorageFactories.stream()
                            .map(f -> f.getClass().getSimpleName())
                            .toList(),
                    storageFactory.getClass().getSimpleName(),
                    primaryFactory != null ? "@Primary" : "@Order");
        }

        StorageFactory effectiveFactory = storageFactory;

        if (properties.getSpill().isEnabled()) {
            effectiveFactory = new SpillStorageFactoryDecorator(
                    storageFactory,
                    properties.getSpill(),
                    metricsOptional.orElse(null),
                    properties.getShutdown().getGracefulTimeoutSec(),
                    properties.getShutdown().getForceTimeoutSec());
            log.info("Disk spill buffer enabled: maxSize={}MB, replayInterval={}s",
                    properties.getSpill().getMaxSizeMb(),
                    properties.getSpill().getReplayIntervalSeconds());
        }

        // metrics=null: ManagerMetrics is set post-construction via setMetrics() below
        ExportersManager manager = new ExportersManager(configuration, effectiveFactory,
                converterOptional.orElse(null), null, eventPresentationMapper);

        metricsOptional.ifPresent(manager::setExportMetrics);
        observationRegistryOptional.ifPresent(manager::setObservationRegistry);

        registryOptional.ifPresent(registry -> {
            ManagerMetrics metrics = new ManagerMetrics(registry, manager::getActiveExportersCount,
                    manager::getAdmissionWaitingCount);
            manager.setMetrics(metrics);
        });

        parserMetricsOptional.ifPresent(manager::setParserMetrics);
        converterMetricsOptional.ifPresent(manager::setConverterMetrics);

        return manager;
    }
}
