package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.exporter.alloy.AlloyAuthUtils;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.alloy.AlloyStorageSettings;
import com.onec.log.exporter.auth.AbstractStorageNode;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.file.FileExportFormat;
import com.onec.log.exporter.file.FileStorage;
import com.onec.log.exporter.file.FileStorageSettings;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.logstash.LogstashStorageSettings;
import com.onec.log.exporter.loki.CompressionType;
import com.onec.log.exporter.loki.LokiAuthUtils;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.exporter.loki.PayloadFormat;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import com.onec.log.exporter.victorialogs.VictoriaLogsAuthUtils;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorage;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorageSettings;
import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.DynamicStorageConfig;
import com.onec.log.manager.StorageFactory;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/**
 * Storage factory that creates storage backends from UI-configured settings.
 *
 * <p>Bridges the gap between storages configured via the web UI ({@link ActiveStorageProvider})
 * and the export pipeline that requires a {@link StorageFactory}. This factory is registered
 * as a bean only when no property-based storage factory is configured and an
 * {@link ActiveStorageProvider} bean is available.
 *
 * @see ActiveStorageProvider
 * @see DynamicStorageConfig
 */
final class DynamicStorageFactory implements StorageFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger(DynamicStorageFactory.class);

    private final ActiveStorageProvider provider;
    private final @Nullable ExportMetrics metrics;
    private final ExecutorService executorService;
    private final OnecLogProperties properties;

    DynamicStorageFactory(ActiveStorageProvider provider,
                          @Nullable ExportMetrics metrics,
                          ExecutorService executorService,
                          OnecLogProperties properties) {
        this.provider = Objects.requireNonNull(provider, "provider must not be null");
        this.metrics = metrics;
        this.executorService = Objects.requireNonNull(executorService, "executorService must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        return createStorage(databaseName, null, null);
    }

    @Override
    public EventLogWriter createStorage(String databaseName, @Nullable String storageId) {
        return createStorage(databaseName, storageId, null);
    }

    @Override
    public EventLogWriter createStorage(String databaseName, @Nullable String storageId,
                                        @Nullable String storageQualifier) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        if (databaseName.isBlank()) {
            throw new IllegalArgumentException("databaseName must not be blank");
        }

        DynamicStorageConfig config;
        if (storageId != null) {
            config = provider.getStorageConfig(storageId)
                    .orElseThrow(() -> new ConfigurationException(
                            "Storage not found: " + storageId));
        } else {
            config = provider.getActiveStorageConfig()
                    .orElseThrow(() -> new ConfigurationException(
                            "No active storage configured. Configure a storage backend via the UI before starting export."));
        }

        LOGGER.info("Creating dynamic storage '{}' for database '{}' (storageId: {}, qualifier: {})",
                config.type(), databaseName, storageId, storageQualifier);

        return switch (config.type().toLowerCase(java.util.Locale.ROOT)) {
            case "clickhouse" -> createClickHouseStorage(config, databaseName, storageQualifier);
            case "elasticsearch" -> createElasticSearchStorage(config, databaseName, storageQualifier);
            case "opensearch" -> createOpenSearchStorage(config, databaseName, storageQualifier);
            case "logstash" -> createLogstashStorage(config, databaseName, storageId, storageQualifier);
            case "loki" -> createLokiStorage(config, databaseName, storageId, storageQualifier);
            case "alloy" -> createAlloyStorage(config, databaseName, storageId, storageQualifier);
            case "victorialogs" -> createVictoriaLogsStorage(config, databaseName, storageId, storageQualifier);
            case "file" -> createFileStorage(config, databaseName, storageId, storageQualifier);
            default -> throw new ConfigurationException("Unsupported storage type: " + config.type());
        };
    }

    private EventLogWriter createClickHouseStorage(DynamicStorageConfig config, String databaseName,
                                                   @Nullable String storageQualifier) {
        String base = ClickHouseStorageFactoryBean.buildBaseConnectionString(
                config.url(), config.username(), config.password());
        String connectionString = ClickHouseClient.hasDatabaseInUrl(config.url())
                ? base
                : base + "Database=" + databaseName + ";";

        connectionString = appendClickHouseSslParams(connectionString, config);

        return ClickHouseStorage.builder(connectionString)
                .metrics(metrics)
                .executorService(executorService)
                .storageQualifier(storageQualifier)
                .build();
    }

    static String appendClickHouseSslParams(String connectionString, DynamicStorageConfig config) {
        String path = config.truststorePath();
        if (path == null || path.isBlank()) {
            return connectionString;
        }

        String normalizedPath = path.replace('\\', '/');
        String lowerPath = normalizedPath.toLowerCase(java.util.Locale.ROOT);
        if (lowerPath.endsWith(".pem") || lowerPath.endsWith(".crt") || lowerPath.endsWith(".cer")) {
            return connectionString + "sslrootcert=" + ClickHouseClient.encodeConnectionStringValue(normalizedPath) + ";";
        }

        StringBuilder sb = new StringBuilder(connectionString);
        // The same encoder as everywhere else — this class and ClickHouseStorageFactoryBean write into
        // the *same* connection string, and until 2.9 they used two different, mutually incompatible
        // schemes. The path comes from the web UI, so C:\certs\a;b\ca.p12 would otherwise cut the
        // connection string in half.
        sb.append("trust_store=").append(ClickHouseClient.encodeConnectionStringValue(normalizedPath)).append(';');

        String storeType = (lowerPath.endsWith(".p12") || lowerPath.endsWith(".pfx")) ? "PKCS12" : "JKS";
        sb.append("key_store_type=").append(storeType).append(';');

        String password = config.truststorePassword();
        if (password != null && !password.isBlank()) {
            sb.append("key_store_password=").append(ClickHouseClient.encodeConnectionStringValue(password)).append(';');
        }

        return sb.toString();
    }

    private static void applySslInsecure(AbstractStorageNode node, DynamicStorageConfig config) {
        if (Boolean.TRUE.equals(config.sslInsecure())) {
            node.setSslVerificationEnabled(false);
        }
    }

    private static void applySslTruststore(AbstractStorageNode node, DynamicStorageConfig config) {
        if (config.truststorePath() != null && !config.truststorePath().isBlank()) {
            node.setTruststorePath(config.truststorePath());
        }
        if (config.truststorePassword() != null && !config.truststorePassword().isEmpty()) {
            node.setTruststorePassword(config.truststorePassword());
        }
    }

    private static void applySslConfig(AbstractStorageNode node, DynamicStorageConfig config) {
        applySslInsecure(node, config);
        applySslTruststore(node, config);
    }

    /**
     * Applies the optional {@code refreshInterval} from the dynamic config to the given setter,
     * skipping {@code null}/blank values so the storage default is preserved.
     */
    private static void applyRefreshInterval(DynamicStorageConfig config,
                                             Consumer<String> setter) {
        String value = config.refreshInterval();
        if (value != null && !value.isBlank()) {
            setter.accept(value);
        }
    }

    private EventLogWriter createElasticSearchStorage(DynamicStorageConfig config, String databaseName,
                                                      @Nullable String storageQualifier) {
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.setIndex(databaseName);
        settings.setStorageQualifier(storageQualifier);
        settings.setSeparation(config.separation() != null ? config.separation() : "");
        settings.setDeterministicIds(Boolean.TRUE.equals(config.deterministicIds()));
        applyRefreshInterval(config, settings::setRefreshInterval);

        ElasticSearchNode node = new ElasticSearchNode();
        node.setHost(config.url());
        node.setUserName(config.username());
        node.setPassword(config.password());
        if (config.apiKey() != null && !config.apiKey().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.API_KEY);
            node.setApiKey(config.apiKey());
        } else if (config.username() != null && !config.username().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }
        applySslConfig(node, config);
        settings.getNodes().add(node);

        return new ElasticSearchStorage(settings, null, metrics);
    }

    private EventLogWriter createOpenSearchStorage(DynamicStorageConfig config, String databaseName,
                                                   @Nullable String storageQualifier) {
        OpenSearchStorageSettings settings = new OpenSearchStorageSettings();
        settings.setIndex(databaseName);
        settings.setStorageQualifier(storageQualifier);
        settings.setSeparation(config.separation() != null ? config.separation() : "");
        settings.setDeterministicIds(Boolean.TRUE.equals(config.deterministicIds()));
        applyRefreshInterval(config, settings::setRefreshInterval);

        OpenSearchNode node = new OpenSearchNode();
        node.setHost(config.url());
        node.setUserName(config.username());
        node.setPassword(config.password());
        if (config.apiKey() != null && !config.apiKey().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.API_KEY);
            node.setApiKey(config.apiKey());
        } else if (config.username() != null && !config.username().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }
        applySslConfig(node, config);
        settings.getNodes().add(node);

        return new OpenSearchStorage(settings, null, metrics);
    }

    private EventLogWriter createLogstashStorage(DynamicStorageConfig config, String databaseName,
                                                    @Nullable String storageId,
                                                    @Nullable String storageQualifier) {
        LogstashStorageSettings settings = new LogstashStorageSettings();
        // Appending the qualifier to the Logstash index changes the downstream index name and thus the
        // Logstash-side ILM/mapping, so it is gated behind an opt-in flag (default off) pending
        // coordination with the Logstash pipeline owners. When off, cursor isolation (the qualifier-keyed
        // cursor file) still applies; only the target index stays the bare database name.
        boolean appendQualifier = Boolean.getBoolean("onec.log.logstash.append-qualifier-to-index");
        String index = (appendQualifier && storageQualifier != null && !storageQualifier.isBlank())
                ? databaseName + "-" + storageQualifier
                : databaseName;
        settings.setIndex(index);
        settings.setStorageQualifier(storageQualifier);
        settings.setSeparation(config.separation() != null ? config.separation() : "");

        LogstashNode node = new LogstashNode();
        node.setHost(config.url());
        applySslConfig(node, config);
        settings.getNodes().add(node);

        Path cursorFilePath = StorageNameUtils.resolveCursorFilePathWithMigration(
                properties.getLogstash().getCursorFilePath(), "logstash", databaseName, storageId, storageQualifier);
        return new LogstashStorage(settings, cursorFilePath, null, metrics);
    }

    private EventLogWriter createLokiStorage(DynamicStorageConfig config, String databaseName,
                                                @Nullable String storageId,
                                                @Nullable String storageQualifier) {
        LokiStorageSettings settings = new LokiStorageSettings();
        settings.setDatabaseName(databaseName);
        settings.setStorageQualifier(storageQualifier);
        settings.setTenantId(config.tenantId() != null ? config.tenantId() : "");
        settings.setMaxLineBytes(properties.getLoki().getMaxLineBytes());
        settings.setMaxBatchBytes(properties.getLoki().getMaxBatchBytes());

        if (Boolean.TRUE.equals(config.protobufEnabled())) {
            settings.setPayloadFormat(PayloadFormat.PROTOBUF);
            settings.setCompressionType(CompressionType.SNAPPY);
        } else {
            settings.setCompressionType(resolveCompressionType(config.gzipEnabled()));
        }

        var lokiNodes = LokiAuthUtils.resolveNodes(
                null,
                config.url(),
                config.username(),
                config.password(),
                config.bearerToken(),
                config.tenantId()
        );
        lokiNodes.forEach(n -> applySslConfig(n, config));
        settings.getNodes().addAll(lokiNodes);

        Path cursorFilePath = StorageNameUtils.resolveCursorFilePathWithMigration(
                properties.getLoki().getCursorFilePath(), "loki", databaseName, storageId, storageQualifier);
        return new LokiStorage(settings, cursorFilePath, null, metrics);
    }

    private EventLogWriter createAlloyStorage(DynamicStorageConfig config, String databaseName,
                                                 @Nullable String storageId,
                                                 @Nullable String storageQualifier) {
        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.setDatabaseName(databaseName);
        settings.setStorageQualifier(storageQualifier);
        settings.setGzipEnabled(Boolean.TRUE.equals(config.gzipEnabled()));

        var alloyNodes = AlloyAuthUtils.resolveNodes(
                null,
                config.url(),
                config.username(),
                config.password(),
                config.bearerToken()
        );
        alloyNodes.forEach(n -> applySslConfig(n, config));
        settings.getNodes().addAll(alloyNodes);

        Path cursorFilePath = StorageNameUtils.resolveCursorFilePathWithMigration(
                properties.getAlloy().getCursorFilePath(), "alloy", databaseName, storageId, storageQualifier);
        return new AlloyStorage(settings, cursorFilePath, null, metrics);
    }

    private EventLogWriter createVictoriaLogsStorage(DynamicStorageConfig config, String databaseName,
                                                        @Nullable String storageId,
                                                        @Nullable String storageQualifier) {
        VictoriaLogsStorageSettings settings = new VictoriaLogsStorageSettings();
        settings.setDatabaseName(databaseName);
        settings.setStorageQualifier(storageQualifier);
        settings.setAccountId(config.accountId() != null ? config.accountId() : "");
        settings.setProjectId(config.projectId() != null ? config.projectId() : "");
        settings.setGzipEnabled(Boolean.TRUE.equals(config.gzipEnabled()));

        var vlNodes = VictoriaLogsAuthUtils.resolveNodes(
                null,
                config.url(),
                config.username(),
                config.password(),
                config.bearerToken(),
                config.accountId(),
                config.projectId()
        );
        vlNodes.forEach(n -> applySslConfig(n, config));
        settings.getNodes().addAll(vlNodes);

        Path cursorFilePath = StorageNameUtils.resolveCursorFilePathWithMigration(
                properties.getVictorialogs().getCursorFilePath(), "victorialogs", databaseName, storageId, storageQualifier);
        return new VictoriaLogsStorage(settings, cursorFilePath, null, metrics);
    }

    private EventLogWriter createFileStorage(DynamicStorageConfig config, String databaseName,
                                                @Nullable String storageId,
                                                @Nullable String storageQualifier) {
        FileStorageSettings settings = buildFileSettings(config, databaseName, storageQualifier);
        Path cursorFilePath = StorageNameUtils.resolveCursorFilePathWithMigration(
                properties.getFile().getCursorFilePath(), "file", databaseName, storageId, storageQualifier);
        return new FileStorage(settings, cursorFilePath, null);
    }

    /**
     * @apiNote Split out of {@link #createFileStorage} so tests can assert that global properties
     *          actually reach the settings; constructing the storage would hide that.
     */
    FileStorageSettings buildFileSettings(DynamicStorageConfig config, String databaseName,
                                          @Nullable String storageQualifier) {
        FileStorageSettings settings = new FileStorageSettings();
        settings.setDatabaseName(databaseName);
        settings.setStorageQualifier(storageQualifier);
        settings.setFormat(config.fileFormat() != null
                ? FileExportFormat.fromString(config.fileFormat())
                : FileExportFormat.JSON);
        settings.setMaxFileSizeMb(config.maxFileSizeMb() != null ? config.maxFileSizeMb() : 100);
        settings.setRotationEnabled(config.rotationEnabled() == null || config.rotationEnabled());
        // Durability is deliberately global while every other File knob here is per-storage: it is a
        // property of the host's disk, not of one operator-defined destination. Storages created from
        // storages.json therefore read onec.log.file.fsync directly — without this line the flag would
        // be a silent no-op for exactly the storages the server creates at runtime.
        settings.setFsync(properties.getFile().isFsync());

        String dir = config.outputDirectory();
        settings.setOutputDirectory(dir != null && !dir.isBlank()
                ? Paths.get(dir)
                : Paths.get(System.getProperty("java.io.tmpdir"), "1cexporter-file"));
        return settings;
    }

    private static CompressionType resolveCompressionType(Boolean gzipEnabled) {
        if (gzipEnabled == null) {
            return CompressionType.GZIP;
        }
        return gzipEnabled ? CompressionType.GZIP : CompressionType.NONE;
    }
}
