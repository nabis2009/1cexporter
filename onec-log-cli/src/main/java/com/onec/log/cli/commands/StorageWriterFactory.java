package com.onec.log.cli.commands;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.alloy.AlloyStorageSettings;
import com.onec.log.exporter.auth.ApiKeyAuthConfigurable;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.auth.BearerAuthConfigurable;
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
        if (!CliStringUtils.isBlank(truststorePath)) {
            configureTruststoreSystemProperties(truststorePath, truststorePassword);
        }
        return ClickHouseStorage.builder(url)
                .logger(logger)
                .build();
    }

    private static void configureTruststoreSystemProperties(String truststorePath, String truststorePassword) {
        Path path = Path.of(truststorePath);
        if (!Files.exists(path)) {
            throw new ExportCommandException("Error: truststore file not found: " + truststorePath);
        }
        String lowerPath = truststorePath.toLowerCase(java.util.Locale.ROOT);
        if (lowerPath.endsWith(".pem") || lowerPath.endsWith(".crt") || lowerPath.endsWith(".cer")) {
            throw new ExportCommandException(
                    "Error: PEM truststore is not supported via --ch-truststore for ClickHouse JDBC. Use JKS or PKCS12.");
        }
        String storeType = (lowerPath.endsWith(".p12") || lowerPath.endsWith(".pfx")) ? "PKCS12" : "JKS";
        System.setProperty("javax.net.ssl.trustStore", truststorePath);
        System.setProperty("javax.net.ssl.trustStoreType", storeType);
        if (!CliStringUtils.isBlank(truststorePassword)) {
            System.setProperty("javax.net.ssl.trustStorePassword", truststorePassword);
        }
        logger.info("Configured SSL truststore: {} (type={})", truststorePath, storeType);
    }

    static EventLogWriter createElasticSearchWriter(
            String hosts, String index, String apiKey,
            String user, String password, boolean insecure, boolean deterministicIds,
            String refreshInterval) {
        if (CliStringUtils.isBlank(hosts)) {
            throw new ExportCommandException("Error: --es-hosts is required for ElasticSearch export.");
        }
        if (CliStringUtils.isBlank(index)) {
            throw new ExportCommandException("Error: --es-index is required for ElasticSearch export.");
        }

        var auth = ResolvedAuth.resolve(apiKey, null, user, password);
        var nodes = parseHostNodes(hosts, "--es-hosts", ElasticSearchNode::new, ElasticSearchNode::setHost, node -> {
            node.setSslVerificationEnabled(!insecure);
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
            String user, String password, boolean insecure, boolean deterministicIds,
            String refreshInterval) {
        if (CliStringUtils.isBlank(hosts)) {
            throw new ExportCommandException("Error: --os-hosts is required for OpenSearch export.");
        }
        if (CliStringUtils.isBlank(index)) {
            throw new ExportCommandException("Error: --os-index is required for OpenSearch export.");
        }

        var auth = ResolvedAuth.resolve(apiKey, null, user, password);
        var nodes = parseHostNodes(hosts, "--os-hosts", OpenSearchNode::new, OpenSearchNode::setHost, node -> {
            node.setSslVerificationEnabled(!insecure);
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
            String hosts, String index, boolean insecure, Path cursorFile) {
        if (CliStringUtils.isBlank(hosts)) {
            throw new ExportCommandException("Error: --ls-hosts is required for Logstash export.");
        }

        var nodes = parseHostNodes(hosts, "--ls-hosts", LogstashNode::new, LogstashNode::setHost,
                node -> node.setSslVerificationEnabled(!insecure));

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
            String tenantId, boolean insecure, Path cursorFile, boolean protobuf) {
        if (CliStringUtils.isBlank(url)) {
            throw new ExportCommandException("Error: --loki-url is required for Loki export.");
        }

        var auth = ResolvedAuth.resolve(null, bearerToken, user, password);
        var node = new LokiNode();
        node.setHost(url.trim());
        node.setSslVerificationEnabled(!insecure);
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
            boolean insecure, Path cursorFile) {
        if (CliStringUtils.isBlank(url)) {
            throw new ExportCommandException("Error: --alloy-url is required for Alloy export.");
        }

        var auth = ResolvedAuth.resolve(null, bearerToken, user, password);
        var node = new AlloyNode();
        node.setHost(url.trim());
        node.setSslVerificationEnabled(!insecure);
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
        node.setSslVerificationEnabled(!params.insecure());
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
