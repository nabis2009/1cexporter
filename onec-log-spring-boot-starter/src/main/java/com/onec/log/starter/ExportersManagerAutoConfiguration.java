package com.onec.log.starter;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.SpillTempFileSweeper;
import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.ManagerMetrics;
import com.onec.log.manager.NoneStorageFactory;
import com.onec.log.manager.StorageFactory;
import com.onec.log.parser.reader.ParserMetrics;
import com.onec.log.starter.properties.OnecLogSpillProperties;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import org.jetbrains.annotations.Nullable;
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
import org.springframework.core.Ordered;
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

    /** Name of the export factory bean — the documented extension point (docs/EXTENSION_POINTS.md). */
    static final String EXPORT_STORAGE_FACTORY = "exportStorageFactory";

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
        config.setMaxRestartDelaySec(properties.getExporter().getMaxRestartDelaySec());
        config.setRetryAttempts(properties.getExporter().getRetryAttempts());
        config.setRetryBaseDelayMs(properties.getExporter().getRetryBaseDelayMs());
        config.setIdlePauseMs(properties.getExporter().getIdlePauseMs());
        config.setMaxConcurrentExporters(properties.getExporter().getMaxConcurrentExporters());
        config.setBusyLeaseMs(properties.getExporter().getBusyLeaseMs());
        config.setReferenceResolutionTimeoutSec(properties.getConverter().getReferenceResolutionTimeoutSec());
        config.setLgfCacheMaxSize(properties.getParser().getLgfCacheMaxSize());
        config.setLgfCacheTtlSec(properties.getParser().getLgfCacheTtlSec());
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
     *
     * <p>Deliberately not {@code @Primary}: ambiguity between simultaneously enabled backends is
     * resolved by {@link #exportStorageFactory(ObjectProvider, Map)}, which picks by
     * {@code onec.log.exporter.preferred-storage} and then by {@link Order}, returning this very
     * bean when ClickHouse is selected. {@code @Primary} here used to collide with
     * the {@code @Bean @Primary StorageFactory} extension point documented in
     * docs/EXTENSION_POINTS.md — see ADR-0003.
     *
     * @param metricsOptional optional export metrics for monitoring
     * @param storageExecutorService executor for storage I/O operations
     * @return factory for creating ClickHouse storage instances
     */
    @Bean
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
     * The export factory: a single, stably named bean the application can replace, declared after every
     * backend factory so that their {@code @ConditionalOnMissingBean(StorageFactory.class)} conditions
     * are evaluated without it.
     *
     * <p>Selection strategy:
     * <ol>
     *   <li>If {@code onec.log.exporter.preferred-storage} is set and the matching backend bean is
     *       registered, that bean is returned.</li>
     *   <li>If the preferred backend is unavailable (disabled, {@code NONE}, or {@code PENDING}),
     *       a warning is logged and the {@link Order} fallback applies — matching
     *       {@code onec.log.query.preferred-storage}.</li>
     *   <li>Otherwise the candidate with the lowest {@link Order} value is returned.</li>
     * </ol>
     *
     * <p>It returns the chosen per-backend bean <em>itself</em> rather than a
     * wrapper around it (the same shape as {@code QueryServiceAutoConfiguration#primaryEventLogQueryService}), so
     * {@code getBean(StorageFactory.class)} keeps yielding the very {@code *StorageFactoryBean} it
     * yielded before ADR-0003 in every backend combination — this bean is a second name for
     * an existing instance, not a new implementation on the export path.
     *
     * <p>Being the only {@code @Primary} factory of the starter is what frees {@code @Primary} for the
     * application; {@link StorageFactoryPrimaryPostProcessor} hands the flag over when the application
     * declares its own factory. {@code destroyMethod = ""} because the returned instance is destroyed
     * under its own bean name.
     *
     * <p>{@code @Order(HIGHEST_PRECEDENCE)} is about that shared instance, not about precedence among
     * backends — this bean excludes itself when picking. Spring resolves the order of a streamed
     * bean through an identity lookup instance → bean name, and the chosen factory is now reachable
     * under two names; without an order here the alias could answer that lookup and sort the elected
     * factory <em>last</em> in every {@code orderedStream()} of {@link StorageFactory}. Whichever name
     * answers it now, the elected factory comes first.
     *
     * <p>The spill decorator is deliberately not applied here but in
     * {@link #exportersManager}: replacing this bean by name must not silently cost
     * the application its disk spill buffer.
     *
     * @param storageFactories       the per-backend candidates; excludes this bean, as Spring never injects a
     *                               bean into its own multi-element dependency
     * @param storageFactoriesByName the same candidates keyed by bean name, used to resolve
     *                               {@code onec.log.exporter.preferred-storage}
     * @return the storage factory export will use
     */
    @Bean(name = EXPORT_STORAGE_FACTORY, destroyMethod = "")
    @Primary
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @ConditionalOnMissingBean(name = EXPORT_STORAGE_FACTORY)
    StorageFactory exportStorageFactory(ObjectProvider<StorageFactory> storageFactories,
                                        Map<String, StorageFactory> storageFactoriesByName) {
        StorageType preferredStorage = properties.getExporter().getPreferredStorage();
        if (preferredStorage != null) {
            StorageFactory preferred = findExportFactoryByStorageType(preferredStorage, storageFactoriesByName);
            if (preferred != null) {
                log.info("Export: using preferred storage backend: {}", preferredStorage);
                return preferred;
            }
            log.warn("Export: preferred storage {} is not available, falling back to default @Order precedence",
                    preferredStorage);
        }
        return storageFactories.orderedStream()
                .findFirst()
                .orElseThrow(ExportersManagerAutoConfiguration::noFactoryAvailable);
    }

    private static @Nullable StorageFactory findExportFactoryByStorageType(
            StorageType storageType, Map<String, StorageFactory> storageFactoriesByName) {
        String beanName = switch (storageType) {
            case CLICKHOUSE -> "clickHouseStorageFactory";
            case ELASTICSEARCH -> "elasticSearchStorageFactory";
            case OPENSEARCH -> "openSearchStorageFactory";
            case LOGSTASH -> "logstashStorageFactory";
            case LOKI -> "lokiStorageFactory";
            case ALLOY -> "alloyStorageFactory";
            case VICTORIALOGS -> "victoriaLogsStorageFactory";
            case FILE -> "fileStorageFactory";
            case PENDING, NONE -> null;
        };
        return beanName != null ? storageFactoriesByName.get(beanName) : null;
    }

    /**
     * Static, as {@link org.springframework.beans.factory.config.BeanFactoryPostProcessor}s are created
     * very early and a non-static factory method would instantiate this configuration class with them.
     *
     * @return post-processor keeping a single primary {@link StorageFactory} definition
     */
    @Bean
    static StorageFactoryPrimaryPostProcessor storageFactoryPrimaryPostProcessor() {
        return new StorageFactoryPrimaryPostProcessor();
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
     * <p><strong>Choosing the factory.</strong> There is exactly one primary {@link StorageFactory} in
     * the context — {@link #exportStorageFactory(ObjectProvider, Map)}, or the application's own factory
     * once {@link StorageFactoryPrimaryPostProcessor} has handed the flag over — so
     * {@link ObjectProvider#getIfUnique()} resolves it in a single step. The {@code @Order} fallback
     * below stays as a safety net for a context whose primary was cleared without a replacement.
     *
     * <p>Resolving by order alone instead would silently outrank a user factory declared as
     * {@code @Bean @Primary StorageFactory}, the extension point documented in
     * docs/EXTENSION_POINTS.md; leaving {@code @Primary} on a backend factory, as the starter did
     * before ADR-0003, made that same extension point fail the context outright (issue #43).
     *
     * @param configuration exporter settings
     * @param storageFactories all storage factory candidates, for choosing the one export uses —
     *                         only the provider knows which of them is primary
     * @param storageFactoriesByName the same candidates keyed by bean name, for the diagnostics below —
     *                               only the names tell a backend from the export factory
     * @param metricsOptional optional export metrics for spill monitoring
     * @param converterOptional optional event log converter for DI
     * @return the exporters lifecycle manager
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    ExportersManager exportersManager(Configuration configuration,
                                      ObjectProvider<StorageFactory> storageFactories,
                                      Map<String, StorageFactory> storageFactoriesByName,
                                      Optional<ExportMetrics> metricsOptional,
                                      Optional<EventLogConverter> converterOptional,
                                      Optional<MeterRegistry> registryOptional,
                                      Optional<ObservationRegistry> observationRegistryOptional,
                                      Optional<ParserMetrics> parserMetricsOptional,
                                      Optional<ConverterMetrics> converterMetricsOptional,
                                      EventPresentationMapper eventPresentationMapper) {
        StorageFactory primaryFactory = storageFactories.getIfUnique();
        StorageFactory storageFactory = primaryFactory != null
                ? primaryFactory
                : storageFactories.orderedStream()
                        .findFirst()
                        .orElseThrow(ExportersManagerAutoConfiguration::noFactoryAvailable);

        // Counted by bean name, not by instance: exportStorageFactory is a second name for the elected
        // per-backend bean when the starter declares it, and a wholly separate instance when the
        // application replaces it by name. Either way it is not a backend of its own, and either way
        // counting it would announce a multi-backend setup to someone running a single backend.
        // An application factory declared under any other name does count here — it is a candidate the
        // operator should know about, even though "backends" is a loose word for it.
        List<String> enabledBackends = storageFactoriesByName.entrySet().stream()
                .filter(entry -> !EXPORT_STORAGE_FACTORY.equals(entry.getKey()))
                .map(entry -> entry.getValue().getClass().getSimpleName())
                .toList();

        if (enabledBackends.size() > 1) {
            // The mechanism behind the choice is not named here: the primary bean is the export factory,
            // which itself picks by @Order, so "the primary bean won" no longer means @Primary decided.
            // What moved the primary flag is logged, once, by StorageFactoryPrimaryPostProcessor.
            log.warn("Multiple storage backends enabled ({}); export will use {}. "
                    + "Disable the unused ones — or drop the extra factory, if one of these is yours — "
                    + "to avoid confusion.",
                    enabledBackends,
                    storageFactory.getClass().getSimpleName());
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
            ManagerMetrics metrics = new ManagerMetrics(registry, manager);
            manager.setMetrics(metrics);
        });

        parserMetricsOptional.ifPresent(manager::setParserMetrics);
        converterMetricsOptional.ifPresent(manager::setConverterMetrics);

        return manager;
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "onec.log.spill", name = "enabled", havingValue = "true", matchIfMissing = true)
    SpillTempFileSweeper spillTempFileSweeper() {
        Path baseDir = OnecLogSpillProperties.resolveBaseDirectory(properties.getSpill().getDirectory());
        return SpillTempFileSweeper.startScheduled(baseDir);
    }

    // Both callers state the same impossibility: noneStorageFactory registers whenever nothing else did.
    private static IllegalStateException noFactoryAvailable() {
        return new IllegalStateException("No StorageFactory bean is available; noneStorageFactory should "
                + "have been registered as a fallback");
    }
}
