package com.onec.log.cli.commands;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.alloy.AlloyStorageSettings;
import com.onec.log.exporter.auth.AbstractStorageNode;
import com.onec.log.exporter.auth.ApiKeyAuthConfigurable;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.auth.BearerAuthConfigurable;
import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.logstash.LogstashStorageSettings;
import com.onec.log.exporter.loki.CompressionType;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.exporter.loki.PayloadFormat;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorage;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorageSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class StorageWriterFactory {

    private static final Logger logger = LoggerFactory.getLogger(StorageWriterFactory.class);

    private StorageWriterFactory() {}

    /**
     * Applies a non-blank refresh interval CLI value to the given setter, otherwise leaves the
     * storage default in place.
     */
    private static void applyRefreshInterval(String value, Consumer<String> setter) {
        if (!CliStringUtils.isBlank(value)) {
            setter.accept(value);
        }
    }

    static EventLogWriter createClickHouseWriter(String url, String truststorePath, String truststorePassword) {
        if (CliStringUtils.isBlank(url)) {
            throw new ExportCommandException("Error: --ch-url is required for ClickHouse export.");
        }
        String connectionUrl = CliStringUtils.isBlank(truststorePath)
                ? url
                : appendTruststoreParams(url, truststorePath, truststorePassword);
        return ClickHouseStorage.builder(connectionUrl)
                .logger(logger)
                .build();
    }

    /**
     * Passes the truststore to the ClickHouse driver through connection-string parameters.
     *
     * <p>Replaces JVM-wide {@code System.setProperty("javax.net.ssl.trustStorePassword", ...)}, which
     * left the password in the process's system properties for the rest of its life: visible to any
     * code in the JVM and captured by a heap dump, with nothing ever clearing it. The driver accepts
     * the same settings per connection, which is also what the server module already does.
     *
     * <p>Values go through {@link ClickHouseClient#encodeConnectionStringValue(String)} — the same
     * encoder the starter uses, not a copy of it: the connection string is re-parsed on delimiters
     * before it reaches the driver, so an unencoded {@code ;} or {@code =} in a path or password
     * truncates it silently.
     */
    private static String appendTruststoreParams(String url, String truststorePath, String truststorePassword) {
        Path path = Path.of(truststorePath);
        if (!Files.exists(path)) {
            throw new ExportCommandException("Error: truststore file not found: " + truststorePath);
        }
        String normalizedPath = truststorePath.replace('\\', '/');
        String lowerPath = normalizedPath.toLowerCase(Locale.ROOT);

        StringBuilder sb = new StringBuilder(url);
        if (!url.endsWith(";")) {
            sb.append(';');
        }
        if (lowerPath.endsWith(".pem") || lowerPath.endsWith(".crt") || lowerPath.endsWith(".cer")) {
            sb.append("sslrootcert=").append(ClickHouseClient.encodeConnectionStringValue(normalizedPath)).append(';');
            logger.info("Configured SSL root certificate: {}", normalizedPath);
            return sb.toString();
        }

        String storeType = (lowerPath.endsWith(".p12") || lowerPath.endsWith(".pfx")) ? "PKCS12" : "JKS";
        sb.append("trust_store=").append(ClickHouseClient.encodeConnectionStringValue(normalizedPath)).append(';');
        sb.append("key_store_type=").append(storeType).append(';');
        if (!CliStringUtils.isBlank(truststorePassword)) {
            sb.append("key_store_password=").append(ClickHouseClient.encodeConnectionStringValue(truststorePassword)).append(';');
        }
        logger.info("Configured SSL truststore: {} (type={})", normalizedPath, storeType);
        return sb.toString();
    }

    private static void applySsl(AbstractStorageNode node, SslOptions ssl) {
        SslOptions effective = ssl != null ? ssl : SslOptions.DEFAULT;
        node.setSslVerificationEnabled(!effective.insecure());
        if (!CliStringUtils.isBlank(effective.truststorePath())) {
            Path path = Path.of(effective.truststorePath());
            if (!Files.exists(path)) {
                throw new ExportCommandException(
                        "Error: truststore file not found: " + effective.truststorePath());
            }
            node.setTruststorePath(effective.truststorePath());
            if (effective.truststorePassword() != null && !effective.truststorePassword().isEmpty()) {
                node.setTruststorePassword(effective.truststorePassword());
            }
        }
    }

    static EventLogWriter createElasticSearchWriter(
            String hosts, String index, String apiKey,
            String user, String password, SslOptions ssl, boolean deterministicIds,
            String refreshInterval) {
        if (CliStringUtils.isBlank(hosts)) {
            throw new ExportCommandException("Error: --es-hosts is required for ElasticSearch export.");
        }
        if (CliStringUtils.isBlank(index)) {
            throw new ExportCommandException("Error: --es-index is required for ElasticSearch export.");
        }

        var auth = ResolvedAuth.resolve(apiKey, null, user, password);
        var nodes = parseHostNodes(hosts, "--es-hosts", ElasticSearchNode::new, ElasticSearchNode::setHost, node -> {
            applySsl(node, ssl);
            applyApiKeyAuth(node, auth, "Elasticsearch");
        });

        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.setIndex(index);
        settings.setDeterministicIds(deterministicIds);
        applyRefreshInterval(refreshInterval, settings::setRefreshInterval);
        settings.getNodes().addAll(nodes);

        return new ElasticSearchStorage(settings, logger);
    }

    static EventLogWriter createOpenSearchWriter(
            String hosts, String index, String apiKey,
            String user, String password, SslOptions ssl, boolean deterministicIds,
            String refreshInterval) {
        if (CliStringUtils.isBlank(hosts)) {
            throw new ExportCommandException("Error: --os-hosts is required for OpenSearch export.");
        }
        if (CliStringUtils.isBlank(index)) {
            throw new ExportCommandException("Error: --os-index is required for OpenSearch export.");
        }

        var auth = ResolvedAuth.resolve(apiKey, null, user, password);
        var nodes = parseHostNodes(hosts, "--os-hosts", OpenSearchNode::new, OpenSearchNode::setHost, node -> {
            applySsl(node, ssl);
            applyApiKeyAuth(node, auth, "OpenSearch");
        });

        OpenSearchStorageSettings settings = new OpenSearchStorageSettings();
        settings.setIndex(index);
        settings.setDeterministicIds(deterministicIds);
        applyRefreshInterval(refreshInterval, settings::setRefreshInterval);
        settings.getNodes().addAll(nodes);

        return new OpenSearchStorage(settings, logger);
    }

    static EventLogWriter createLogstashWriter(
            String hosts, String index, SslOptions ssl, Path cursorFile) {
        if (CliStringUtils.isBlank(hosts)) {
            throw new ExportCommandException("Error: --ls-hosts is required for Logstash export.");
        }

        var nodes = parseHostNodes(hosts, "--ls-hosts", LogstashNode::new, LogstashNode::setHost,
                node -> applySsl(node, ssl));

        LogstashStorageSettings settings = new LogstashStorageSettings();
        if (!CliStringUtils.isBlank(index)) {
            settings.setIndex(index);
        }
        settings.getNodes().addAll(nodes);

        Path resolvedCursorFile = cursorFile != null ? cursorFile : Path.of(".logstash-cursor");
        return new LogstashStorage(settings, resolvedCursorFile, logger);
    }

    static EventLogWriter createLokiWriter(
            String url, String bearerToken, String user, String password,
            String tenantId, SslOptions ssl, Path cursorFile, boolean protobuf) {
        if (CliStringUtils.isBlank(url)) {
            throw new ExportCommandException("Error: --loki-url is required for Loki export.");
        }

        var auth = ResolvedAuth.resolve(null, bearerToken, user, password);
        var node = new LokiNode();
        node.setHost(url.trim());
        applySsl(node, ssl);
        applyBearerAuth(node, auth, "Loki");
        if (!CliStringUtils.isBlank(tenantId)) {
            node.setTenantId(tenantId);
        }

        LokiStorageSettings settings = new LokiStorageSettings();
        settings.getNodes().add(node);

        if (protobuf) {
            settings.setPayloadFormat(PayloadFormat.PROTOBUF);
            settings.setCompressionType(CompressionType.SNAPPY);
        }

        Path resolvedCursorFile = cursorFile != null ? cursorFile : Path.of(".loki-cursor");
        return new LokiStorage(settings, resolvedCursorFile, logger);
    }

    static EventLogWriter createAlloyWriter(
            String url, String bearerToken, String user, String password,
            SslOptions ssl, Path cursorFile) {
        if (CliStringUtils.isBlank(url)) {
            throw new ExportCommandException("Error: --alloy-url is required for Alloy export.");
        }

        var auth = ResolvedAuth.resolve(null, bearerToken, user, password);
        var node = new AlloyNode();
        node.setHost(url.trim());
        applySsl(node, ssl);
        applyBearerAuth(node, auth, "Alloy");

        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.getNodes().add(node);

        Path resolvedCursorFile = cursorFile != null ? cursorFile : Path.of(".alloy-cursor");
        return new AlloyStorage(settings, resolvedCursorFile);
    }

    static EventLogWriter createVictoriaLogsWriter(VictoriaLogsWriterParams params) {
        if (CliStringUtils.isBlank(params.url())) {
            throw new ExportCommandException("Error: --vl-url is required for VictoriaLogs export.");
        }

        var auth = ResolvedAuth.resolve(null, params.bearerToken(), params.user(), params.password());
        var node = new VictoriaLogsNode();
        node.setHost(params.url().trim());
        applySsl(node, params.ssl());
        applyBearerAuth(node, auth, "VictoriaLogs");
        if (!CliStringUtils.isBlank(params.accountId())) {
            node.setAccountId(params.accountId());
        }
        if (!CliStringUtils.isBlank(params.projectId())) {
            node.setProjectId(params.projectId());
        }

        VictoriaLogsStorageSettings settings = new VictoriaLogsStorageSettings();
        settings.getNodes().add(node);
        settings.setGzipEnabled(params.gzipEnabled());
        if (!CliStringUtils.isBlank(params.msgField())) {
            settings.setMsgField(params.msgField());
        }
        if (!CliStringUtils.isBlank(params.timeField())) {
            settings.setTimeField(params.timeField());
        }
        if (!CliStringUtils.isBlank(params.streamFields())) {
            settings.setStreamFields(params.streamFields());
        }

        Path resolvedCursorFile = params.cursorFile() != null ? params.cursorFile() : Path.of(".victorialogs-cursor");
        return new VictoriaLogsStorage(settings, resolvedCursorFile, logger);
    }

    // --- Auth Application ---

    static void applyApiKeyAuth(ApiKeyAuthConfigurable node, ResolvedAuth auth, String storageName) {
        switch (auth) {
            case ResolvedAuth.None _ -> node.setAuthenticationType(AuthenticationType.NONE);
            case ResolvedAuth.Basic(var u, var p) -> {
                node.setAuthenticationType(AuthenticationType.BASIC);
                node.setUserName(u);
                node.setPassword(p);
            }
            case ResolvedAuth.ApiKey(var id, var key) -> {
                node.setAuthenticationType(AuthenticationType.API_KEY);
                node.setId(id);
                node.setApiKey(key);
            }
            case ResolvedAuth.Bearer _ -> {
                logger.warn("Bearer auth is not supported for {}. Falling back to NONE.", storageName);
                node.setAuthenticationType(AuthenticationType.NONE);
            }
        }
    }

    static void applyBearerAuth(BearerAuthConfigurable node, ResolvedAuth auth, String storageName) {
        switch (auth) {
            case ResolvedAuth.None _ -> node.setAuthenticationType(AuthenticationType.NONE);
            case ResolvedAuth.Basic(var u, var p) -> {
                node.setAuthenticationType(AuthenticationType.BASIC);
                node.setUserName(u);
                node.setPassword(p);
            }
            case ResolvedAuth.Bearer(var token) -> {
                node.setAuthenticationType(AuthenticationType.BEARER);
                node.setBearerToken(token);
            }
            case ResolvedAuth.ApiKey _ -> {
                logger.warn("API Key auth is not supported for {}. Falling back to NONE.", storageName);
                node.setAuthenticationType(AuthenticationType.NONE);
            }
        }
    }

    // --- Generic Helpers ---

    private static <T> List<T> parseHostNodes(String hostsString,
            String optionName,
            Supplier<T> factory,
            BiConsumer<? super T, String> setHost,
            Consumer<? super T> nodeConfigurer) {
        List<T> nodes = new ArrayList<>();
        for (String host : hostsString.split(",")) {
            String trimmed = host.trim();
            if (trimmed.isEmpty()) continue;
            T node = factory.get();
            setHost.accept(node, trimmed);
            nodeConfigurer.accept(node);
            nodes.add(node);
        }
        if (nodes.isEmpty()) {
            throw new ExportCommandException("Error: no valid hosts found in " + optionName);
        }
        return nodes;
    }
}
