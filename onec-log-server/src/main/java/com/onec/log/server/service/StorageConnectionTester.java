package com.onec.log.server.service;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.exporter.elasticsearch.ElasticSearchClientFactory;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.alloy.AlloyAuthUtils;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.loki.LokiAuthUtils;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.opensearch.OpenSearchClientFactory;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.core.util.SslUtils;
import com.onec.log.exporter.util.HttpClientFactory;
import com.onec.log.exporter.victorialogs.VictoriaLogsAuthUtils;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.server.util.LogSanitizer;
import org.apache.hc.core5.http.HttpHost;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Locale;

/**
 * Tests connectivity to various storage backends.
 */
public class StorageConnectionTester {

    private static final Logger log = LoggerFactory.getLogger(StorageConnectionTester.class);
    private static final String HTTPS_INDICATOR = "https://";

    /**
     * A healthy OTLP receiver answers {@code GET /v1/logs} with Method Not Allowed — it only
     * accepts POST there. Treating it as a failure would mark every working Alloy as ERROR.
     */
    private static final int ALLOY_METHOD_NOT_ALLOWED = 405;

    /** Cap on the error text surfaced through the API; JDK/TLS messages can be long. */
    private static final int MAX_ERROR_LENGTH = 300;

    private final int testConnectionTimeoutSec;

    public StorageConnectionTester(int testConnectionTimeoutSec) {
        if (testConnectionTimeoutSec <= 0) {
            throw new IllegalArgumentException("testConnectionTimeoutSec must be positive");
        }
        this.testConnectionTimeoutSec = testConnectionTimeoutSec;
    }

    /**
     * Tests connectivity to the storage backend described by the given DTO.
     */
    public ConnectionResult test(StorageDto dto) {
        String type = dto.getType() != null ? dto.getType().toLowerCase(Locale.ROOT) : "";

        try {
            return switch (type) {
                case "clickhouse" -> runTest(dto, () -> testClickHouseConnection(dto));
                case "elasticsearch" -> runTest(dto, () -> testElasticsearchConnection(dto));
                case "opensearch" -> runTest(dto, () -> testOpenSearchConnection(dto));
                case "logstash" -> runTest(dto, () -> testLogstashConnection(dto));
                case "victorialogs" -> runTest(dto, () -> testVictoriaLogsConnection(dto));
                case "file" -> runTest(dto, () -> testFileConnection(dto));
                case "loki" -> runTest(dto, () -> testLokiConnection(dto));
                case "alloy" -> runTest(dto, () -> testAlloyConnection(dto));
                default ->
                        new ConnectionResult(ConnectionResult.STATUS_ERROR, "Unknown storage type: " + dto.getType());
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Connection test interrupted for {} ({})", dto.getName(), dto.getType(), e);
            return new ConnectionResult(ConnectionResult.STATUS_ERROR, "Connection test interrupted");
        } catch (Exception e) {
            // Sanitized before both uses, not just before the DTO: JDK and TLS exception messages
            // carry text from the remote side, so an unsanitized one reaches the log first.
            String errorMessage = LogSanitizer.sanitize(
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                    MAX_ERROR_LENGTH);
            log.warn("Connection test failed for {} ({}): {}", dto.getName(), dto.getType(), errorMessage, e);
            return new ConnectionResult(ConnectionResult.STATUS_ERROR, errorMessage);
        }
    }

    /**
     * Describes an HTTP status in a fixed vocabulary, never using remote data.
     *
     * <p>The status alone is what the administrator needs to tell "wrong credentials" from "wrong
     * URL"; the response body is not, and echoing it back turned this endpoint into an
     * exfiltration channel for any host reachable from the server (issue #23).
     */
    private static String httpCategory(int statusCode) {
        return switch (statusCode) {
            case 401, 403 -> "authentication/authorization";
            case 404 -> "not found";
            case 408, 504 -> "timeout";
            case 429 -> "rate limited";
            default -> {
                if (statusCode >= 500) {
                    yield "server error";
                }
                if (statusCode >= 400) {
                    yield "client error";
                }
                if (statusCode >= 300) {
                    yield "redirect";
                }
                yield "unexpected status";
            }
        };
    }

    @SuppressWarnings("java:S112")
    private ConnectionResult runTest(StorageDto dto, StorageTest action) throws Exception {
        long start = System.nanoTime();
        action.run();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        log.info("Connection test passed: {} ({}) in {} ms", dto.getName(), dto.getType(), elapsedMs);
        return new ConnectionResult(ConnectionResult.STATUS_CONNECTED, null, elapsedMs);
    }

    @FunctionalInterface
    @SuppressWarnings("java:S112")
    interface StorageTest {
        void run() throws Exception;
    }

    void testClickHouseConnection(StorageDto dto) throws IOException, InterruptedException {
        String url = dto.getUrl();
        validateClickHouseUrl(url);

        String httpBaseUrl = buildClickHouseHttpUrl(url, dto);
        Duration timeout = Duration.ofSeconds(testConnectionTimeoutSec);

        try (HttpClient client = buildClickHouseHttpClient(dto, timeout)) {
            URI queryUri = URI.create(httpBaseUrl + "?query="
                    + URLEncoder.encode("SELECT 1", StandardCharsets.UTF_8));

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(queryUri)
                    .timeout(timeout)
                    .GET();

            addClickHouseAuthentication(requestBuilder, dto);

            HttpResponse<String> response = client.send(
                    requestBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.debug("ClickHouse connection test for {} failed: status={}, body={}",
                        dto.getName(), response.statusCode(),
                        LogSanitizer.sanitize(response.body(), LogSanitizer.URL_MAX_LENGTH));
                throw new IOException("ClickHouse returned HTTP " + response.statusCode()
                        + " (" + httpCategory(response.statusCode()) + ")");
            }
        }
    }

    private static HttpClient buildClickHouseHttpClient(StorageDto dto, Duration timeout) throws IOException {
        if (Boolean.TRUE.equals(dto.getSslInsecure())) {
            return HttpClientFactory.createHttpClient(false, timeout, null);
        }

        String truststorePath = dto.getTruststorePath();
        if (truststorePath != null && !truststorePath.isBlank()) {
            Path path = Path.of(truststorePath);
            if (!Files.exists(path)) {
                throw new IOException("Truststore file not found: " + truststorePath);
            }
            try {
                char[] password = dto.getTruststorePassword() != null && !dto.getTruststorePassword().isEmpty()
                        ? dto.getTruststorePassword().toCharArray()
                        : null;
                SSLContext sslContext = SslUtils.createSslContext(path, password);
                return HttpClient.newBuilder()
                        .connectTimeout(timeout)
                        .sslContext(sslContext)
                        .build();
            } catch (GeneralSecurityException | IOException e) {
                throw new IOException("Failed to load truststore '" + truststorePath + "': " + e.getMessage(), e);
            }
        }

        return HttpClientFactory.createHttpClient(true, timeout, null);
    }

    private static void validateClickHouseUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("ClickHouse URL is not specified");
        }
        String prefix = ClickHouseClient.detectJdbcPrefix(url);
        if (prefix == null) {
            throw new IllegalArgumentException(
                    "Invalid ClickHouse URL format: must start with jdbc:clickhouse://, jdbc:ch://, "
                            + "jdbc:clickhouse:https:// or jdbc:ch:https://");
        }

        String hostPart = url.substring(prefix.length());
        try {
            URI hostUri = URI.create("http://" + hostPart.split("\\?")[0]);
            if (hostUri.getHost() == null) {
                throw new IllegalArgumentException("Invalid ClickHouse URL: missing host");
            }
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("Invalid ClickHouse URL")) {
                throw e;
            }
            throw new IllegalArgumentException("Invalid ClickHouse URL format: " + url, e);
        }
    }

    static String buildClickHouseHttpUrl(String jdbcUrl, StorageDto dto) {
        String prefix = ClickHouseClient.detectJdbcPrefix(jdbcUrl);
        if (prefix == null) {
            throw new IllegalArgumentException("Unsupported ClickHouse JDBC URL: " + jdbcUrl);
        }
        String hostPart = jdbcUrl.substring(prefix.length());
        String hostAndPort = hostPart.split("[/?]")[0];

        boolean useSsl = prefix.contains(HTTPS_INDICATOR)
                || Boolean.TRUE.equals(dto.getSslEnabled())
                || Boolean.TRUE.equals(dto.getSslInsecure())
                || (dto.getTruststorePath() != null && !dto.getTruststorePath().isBlank());

        String scheme = useSsl ? "https" : "http";
        return scheme + "://" + hostAndPort;
    }

    private static void addClickHouseAuthentication(HttpRequest.Builder builder, StorageDto dto) {
        if (dto.getUsername() != null && !dto.getUsername().isEmpty()) {
            builder.header("X-ClickHouse-User", dto.getUsername());
            if (dto.getPassword() != null && !dto.getPassword().isEmpty()) {
                builder.header("X-ClickHouse-Key", dto.getPassword());
            }
        }
    }

    void testElasticsearchConnection(StorageDto dto) throws IOException {
        ElasticSearchNode node = new ElasticSearchNode();
        node.setHost(dto.getUrl());
        node.setUserName(dto.getUsername());
        node.setPassword(dto.getPassword());
        node.setSslVerificationEnabled(!Boolean.TRUE.equals(dto.getSslInsecure()));
        applySslPaths(node, dto);

        if (dto.getUsername() != null && !dto.getUsername().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }

        org.apache.http.HttpHost httpHost = org.apache.http.HttpHost.create(node.getHost());
        RestClientBuilder builder = RestClient.builder(httpHost);
        ElasticSearchClientFactory.configureConnectionSecurity(builder, node);

        int timeoutMs = testConnectionTimeoutSec * 1000;
        builder.setRequestConfigCallback(config -> config
                .setConnectTimeout(timeoutMs)
                .setSocketTimeout(timeoutMs));

        try (RestClient client = builder.build()) {
            int statusCode = client.performRequest(
                    new Request("HEAD", "/")).getStatusLine().getStatusCode();
            if (statusCode != 200) {
                throw new IOException("Elasticsearch returned status: " + statusCode);
            }
        }
    }

    void testOpenSearchConnection(StorageDto dto) throws IOException, URISyntaxException {
        OpenSearchNode node = new OpenSearchNode();
        node.setHost(dto.getUrl());
        node.setUserName(dto.getUsername());
        node.setPassword(dto.getPassword());
        node.setSslVerificationEnabled(!Boolean.TRUE.equals(dto.getSslInsecure()));
        applySslPaths(node, dto);

        if (dto.getUsername() != null && !dto.getUsername().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }

        HttpHost httpHost = HttpHost.create(node.getHost());
        ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder.builder(httpHost);
        OpenSearchClientFactory.configureAuthentication(builder, node);

        try (var transport = builder.build()) {
            OpenSearchClient client = new OpenSearchClient(transport);
            boolean alive = client.ping().value();
            if (!alive) {
                throw new IOException("OpenSearch ping returned false");
            }
        }
    }

    void testLogstashConnection(StorageDto dto) throws IOException {
        LogstashNode node = buildLogstashNode(dto);
        String hostName = node.getHostName();
        int port = node.getPort();

        if (hostName.isBlank()) {
            throw new IllegalArgumentException("Logstash host is not specified");
        }

        int timeoutMs = testConnectionTimeoutSec * 1000;
        try (var socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(hostName, port), timeoutMs);
        }
    }

    void testVictoriaLogsConnection(StorageDto dto) throws IOException, InterruptedException {
        String url = dto.getUrl();
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("VictoriaLogs URL is not specified");
        }

        VictoriaLogsNode node = buildVictoriaLogsNode(dto);
        Duration timeout = Duration.ofSeconds(testConnectionTimeoutSec);

        try (HttpClient client = VictoriaLogsAuthUtils.createHttpClient(node, timeout, null)) {
            URI healthUri = URI.create(url.replaceAll("/+$", "") + "/health");

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(healthUri)
                    .timeout(timeout)
                    .GET();

            VictoriaLogsAuthUtils.addAuthentication(requestBuilder, node);

            // Body discarded, not merely unused: the URL is operator-supplied, so a misbehaving
            // endpoint could otherwise stream an unbounded response into heap on every test call.
            HttpResponse<Void> response = client.send(requestBuilder.build(),
                    HttpResponse.BodyHandlers.discarding());

            if (response.statusCode() >= 400) {
                throw new IOException("VictoriaLogs health check returned HTTP " + response.statusCode()
                        + " (" + httpCategory(response.statusCode()) + ")");
            }
        }
    }

    void testLokiConnection(StorageDto dto) throws IOException, InterruptedException {
        String url = dto.getUrl();
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Loki URL is not specified");
        }

        LokiNode node = buildLokiNode(dto);
        Duration timeout = Duration.ofSeconds(testConnectionTimeoutSec);

        try (HttpClient client = LokiAuthUtils.createHttpClient(node, timeout, null)) {
            URI readyUri = URI.create(url.replaceAll("/+$", "") + "/ready");

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(readyUri)
                    .timeout(timeout)
                    .GET();

            LokiAuthUtils.addAuthentication(requestBuilder, node);

            HttpResponse<String> response = client.send(requestBuilder.build(),
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() >= 400) {
                log.debug("Loki connection test for {} failed: status={}, body={}",
                        dto.getName(), response.statusCode(),
                        LogSanitizer.sanitize(response.body(), LogSanitizer.URL_MAX_LENGTH));
                throw new IOException("Loki readiness check returned HTTP " + response.statusCode()
                        + " (" + httpCategory(response.statusCode()) + ")");
            }
        }
    }

    void testAlloyConnection(StorageDto dto) throws IOException, InterruptedException {
        String url = dto.getUrl();
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Alloy URL is not specified");
        }

        AlloyNode node = buildAlloyNode(dto);
        Duration timeout = Duration.ofSeconds(testConnectionTimeoutSec);

        try (HttpClient client = AlloyAuthUtils.createHttpClient(node, timeout, null)) {
            URI logsUri = URI.create(url.replaceAll("/+$", "") + "/v1/logs");

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(logsUri)
                    .timeout(timeout)
                    .GET();

            AlloyAuthUtils.addAuthentication(requestBuilder, node);

            HttpResponse<Void> response = client.send(requestBuilder.build(),
                    HttpResponse.BodyHandlers.discarding());

            // 405 is the healthy answer: the OTLP receiver only accepts POST on /v1/logs, so a
            // Method Not Allowed proves it is listening and speaking HTTP. Same rule as
            // AlloyStorage.isSuccessfulStatusCode in the exporter module.
            //
            // Rider on this fix: the check used to accept anything below 500, so a 401/403 from a
            // misconfigured token was reported to the administrator as CONNECTED.
            if (response.statusCode() != ALLOY_METHOD_NOT_ALLOWED && response.statusCode() >= 400) {
                throw new IOException("Alloy returned HTTP " + response.statusCode()
                        + " (" + httpCategory(response.statusCode()) + ")");
            }
        }
    }

    void testFileConnection(StorageDto dto) throws IOException {
        String dir = dto.getOutputDirectory();
        if (dir == null || dir.isBlank()) {
            throw new IllegalArgumentException("Output directory is not specified");
        }

        Path path = Path.of(dir);
        if (!Files.exists(path)) {
            Files.createDirectories(path);
        }
        if (!Files.isWritable(path)) {
            throw new IOException("Output directory is not writable: " + dir);
        }
    }

    static VictoriaLogsNode buildVictoriaLogsNode(StorageDto dto) {
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost(dto.getUrl());
        node.setSslVerificationEnabled(!Boolean.TRUE.equals(dto.getSslInsecure()));
        applySslPaths(node, dto);

        if (dto.getBearerToken() != null && !dto.getBearerToken().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BEARER);
            node.setBearerToken(dto.getBearerToken());
        } else if (dto.getUsername() != null && !dto.getUsername().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
            node.setUserName(dto.getUsername());
            node.setPassword(dto.getPassword());
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }

        return node;
    }

    static LokiNode buildLokiNode(StorageDto dto) {
        LokiNode node = new LokiNode();
        node.setHost(dto.getUrl());
        node.setSslVerificationEnabled(!Boolean.TRUE.equals(dto.getSslInsecure()));
        applySslPaths(node, dto);

        if (dto.getBearerToken() != null && !dto.getBearerToken().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BEARER);
            node.setBearerToken(dto.getBearerToken());
        } else if (dto.getUsername() != null && !dto.getUsername().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
            node.setUserName(dto.getUsername());
            node.setPassword(dto.getPassword());
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }

        if (dto.getTenantId() != null && !dto.getTenantId().isEmpty()) {
            node.setTenantId(dto.getTenantId());
        }

        return node;
    }

    static AlloyNode buildAlloyNode(StorageDto dto) {
        AlloyNode node = new AlloyNode();
        node.setHost(dto.getUrl());
        node.setSslVerificationEnabled(!Boolean.TRUE.equals(dto.getSslInsecure()));
        applySslPaths(node, dto);

        if (dto.getBearerToken() != null && !dto.getBearerToken().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BEARER);
            node.setBearerToken(dto.getBearerToken());
        } else if (dto.getUsername() != null && !dto.getUsername().isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
            node.setUserName(dto.getUsername());
            node.setPassword(dto.getPassword());
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }

        return node;
    }

    static LogstashNode buildLogstashNode(StorageDto dto) {
        LogstashNode node = new LogstashNode();
        String url = dto.getUrl();
        if (url != null && !url.isBlank()) {
            String host = url.replaceFirst("^https?://", "");
            node.setHost(host);
        }
        return node;
    }

    private static void applySslPaths(com.onec.log.exporter.auth.AbstractStorageNode node, StorageDto dto) {
        if (dto.getTruststorePath() != null && !dto.getTruststorePath().isBlank()) {
            node.setTruststorePath(dto.getTruststorePath());
        }
        if (dto.getTruststorePassword() != null && !dto.getTruststorePassword().isEmpty()) {
            node.setTruststorePassword(dto.getTruststorePassword());
        }
    }
}
