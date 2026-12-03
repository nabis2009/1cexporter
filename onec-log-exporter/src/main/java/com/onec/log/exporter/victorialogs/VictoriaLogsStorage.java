package com.onec.log.exporter.victorialogs;

import com.onec.log.core.util.UrlUtils;
import com.onec.log.exporter.auth.AbstractHttpStorage;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * VictoriaLogs storage implementation for event log export.
 *
 * <p>Implements {@link com.onec.log.core.EventLogWriter} and {@link com.onec.log.core.EventLogPositionReader} using
 * Java's HttpClient with virtual threads for high-throughput HTTP POST operations
 * to VictoriaLogs's JSON Lines ingestion endpoint ({@code /insert/jsonline}).
 *
 * <p>Features:
 * <ul>
 *   <li>HTTP POST JSON Lines (NDJSON) payloads to VictoriaLogs ingestion endpoint</li>
 *   <li>GZIP compression support for payload optimization</li>
 *   <li>Multi-tenancy via AccountID/ProjectID headers</li>
 *   <li>CircuitBreaker for fault tolerance</li>
 *   <li>Exponential backoff retry with 429 rate limiting support</li>
 *   <li>Virtual threads for async I/O</li>
 *   <li>File-based cursor storage via {@link LogstashCursorStorage}</li>
 *   <li>SSL/TLS support with certificate verification control</li>
 *   <li>NONE, BASIC, and BEARER authentication</li>
 * </ul>
 */
public class VictoriaLogsStorage extends AbstractHttpStorage<VictoriaLogsNode, VictoriaLogsStorage.VictoriaLogsConnection> {

    private static final String STORAGE_TYPE = "victorialogs";
    private static final String CONTENT_TYPE_STREAM_JSON = "application/stream+json";
    private static final String INSERT_PATH = "/insert/jsonline";
    private static final String HEALTH_PATH = "/health";

    record VictoriaLogsConnection(HttpClient httpClient, VictoriaLogsNode node) {}

    private final String databaseName;
    private final String storageQualifier;
    private final String accountId;
    private final String projectId;
    private final boolean gzipEnabled;
    private final String queryParams;

    /**
     * Creates a VictoriaLogsStorage with the given settings.
     */
    public VictoriaLogsStorage(VictoriaLogsStorageSettings settings, Path cursorFilePath) {
        this(settings, cursorFilePath, null, null);
    }

    /**
     * Creates a VictoriaLogsStorage with the given settings and logger.
     */
    public VictoriaLogsStorage(VictoriaLogsStorageSettings settings, Path cursorFilePath, Logger logger) {
        this(settings, cursorFilePath, logger, null);
    }

    /**
     * Creates a VictoriaLogsStorage with all configuration options.
     */
    public VictoriaLogsStorage(VictoriaLogsStorageSettings settings, Path cursorFilePath,
                               Logger logger, ExportMetrics metrics) {
        super(settings, settings.getNodes(),
                new CursorConfig(cursorFilePath, settings.getCursorRetryAttempts(), settings.getCursorRetryDelayMs()),
                logger, metrics, settings.getBatchTimeout());

        this.databaseName = settings.getDatabaseName();
        this.storageQualifier = settings.getStorageQualifier();
        this.accountId = settings.getAccountId();
        this.projectId = settings.getProjectId();
        this.gzipEnabled = settings.isGzipEnabled();
        this.queryParams = buildQueryParams(settings);
    }

    /**
     * Internal constructor for testing purposes.
     */
    protected VictoriaLogsStorage(VictoriaLogsStorageSettings settings,
                                  LogstashCursorStorage cursorStorage,
                                  Logger logger,
                                  ExportMetrics metrics,
                                  HttpClient httpClient,
                                  VictoriaLogsNode activeNode) {
        super(settings, settings.getNodes(),
                new TestConnectionParams<>(cursorStorage, httpClient, activeNode),
                logger, metrics, settings.getBatchTimeout());

        this.databaseName = settings.getDatabaseName();
        this.storageQualifier = settings.getStorageQualifier();
        this.accountId = settings.getAccountId();
        this.projectId = settings.getProjectId();
        this.gzipEnabled = settings.isGzipEnabled();
        this.queryParams = buildQueryParams(settings);
    }

    @Override
    protected String getStorageType() {
        return STORAGE_TYPE;
    }

    @Override
    protected String getHealthCheckPath() {
        return HEALTH_PATH;
    }

    @Override
    protected boolean isSuccessfulStatusCode(int statusCode) {
        return statusCode == HTTP_OK;
    }

    @Override
    protected CompletableFuture<Void> doSendAsync(List<EventLogItem> entities, int attempt) {
        return sendPayloadAsync(entities, attempt);
    }

    @Override
    protected HttpClient newHttpClientForNode(VictoriaLogsNode node) {
        return createHttpClient(node);
    }

    HttpClient createHttpClient(VictoriaLogsNode node) {
        return VictoriaLogsAuthUtils.createHttpClient(node, node.getConnectTimeout(), executor);
    }

    @Override
    protected VictoriaLogsConnection createConnection(HttpClient client, VictoriaLogsNode node) {
        return new VictoriaLogsConnection(client, node);
    }

    @Override
    protected HttpClient getHttpClient(VictoriaLogsConnection connection) {
        return connection.httpClient();
    }

    @Override
    protected Duration getConnectTimeout(VictoriaLogsNode node) {
        return node.getConnectTimeout();
    }

    @Override
    protected RuntimeException createStorageException(String message) {
        return new VictoriaLogsStorageException(message);
    }

    @Override
    protected RuntimeException createStorageException(String message, Throwable cause) {
        return new VictoriaLogsStorageException(message, cause);
    }

    private CompletableFuture<Void> sendPayloadAsync(List<EventLogItem> entities, int attempt) {
        VictoriaLogsConnection connection = connectionManager.getClient();
        return handleResponseWithMdc(sendPayload(connection, entities),
                (response, ex) -> handleResponse(response, ex, entities, attempt, connection));
    }

    private CompletableFuture<HttpResponse<String>> sendPayload(@Nullable VictoriaLogsConnection connection,
                                                                List<EventLogItem> entities) {
        if (connection == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("HTTP client is not connected"));
        }

        try {
            byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(entities, databaseName, storageQualifier);

            byte[] body = gzipEnabled
                    ? VictoriaLogsPayloadBuilder.compressGzip(payload)
                    : payload;

            String insertUrl = UrlUtils.join(connection.node().getHost(), INSERT_PATH) + queryParams;

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(insertUrl))
                    .timeout(effectiveRequestTimeout(connection.node().getResponseTimeout()))
                    .header("Content-Type", CONTENT_TYPE_STREAM_JSON)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));

            if (gzipEnabled) {
                requestBuilder.header("Content-Encoding", "gzip");
            }

            VictoriaLogsAuthUtils.addAuthentication(requestBuilder, connection.node());
            VictoriaLogsAuthUtils.addTenantHeaders(requestBuilder, connection.node(), accountId, projectId);

            return connection.httpClient().sendAsync(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<Void> handleResponse(HttpResponse<String> response, Throwable ex,
                                                   List<EventLogItem> entities, int attempt,
                                                   @Nullable VictoriaLogsConnection connection) {
        if (ex != null) {
            logger.error("Failed to send payload to VictoriaLogs (Attempt {}/{}): {}",
                    attempt + 1, maximumRetries + 1, ex.getMessage());
            return retryWithStrategy(entities, attempt, ex, connection);
        }

        int statusCode = response.statusCode();

        if (statusCode == HTTP_OK) {
            logger.debug("{} items sent to VictoriaLogs", entities.size());
            return CompletableFuture.completedFuture(null);
        }

        if (statusCode == HTTP_TOO_MANY_REQUESTS || statusCode == HTTP_SERVICE_UNAVAILABLE) {
            logger.warn("Rate limited ({}) from VictoriaLogs, will retry with backoff", statusCode);
            return retryWithStrategy(entities, attempt,
                    new VictoriaLogsStorageException("Rate limited: " + statusCode), false,
                    retryAfter(response).orElse(null));
        }

        if (isNonRetryableClientError(statusCode)) {
            logger.error("Non-retryable client error {} from VictoriaLogs: {}. Batch of {} items will "
                            + "be spilled if enabled (not retried; circuit breaker unaffected).",
                    statusCode, response.body(), entities.size());
            return CompletableFuture.failedFuture(
                    new VictoriaLogsStorageException("Non-retryable client error: " + statusCode, false));
        }

        if (logger.isErrorEnabled()) {
            logger.error("Unexpected response {} from VictoriaLogs: {}",
                    statusCode, response.body());
        }
        return retryWithStrategy(entities, attempt,
                new VictoriaLogsStorageException("Unexpected HTTP status: " + statusCode), connection);
    }

    private static String buildQueryParams(VictoriaLogsStorageSettings settings) {
        var sb = new StringBuilder();
        String sep = "?";

        if (settings.getMsgField() != null && !settings.getMsgField().isEmpty()) {
            sb.append(sep).append("_msg_field=").append(urlEncode(settings.getMsgField()));
            sep = "&";
        }
        if (settings.getTimeField() != null && !settings.getTimeField().isEmpty()) {
            sb.append(sep).append("_time_field=").append(urlEncode(settings.getTimeField()));
            sep = "&";
        }
        String streamFields = resolveStreamFields(settings);
        if (!streamFields.isEmpty()) {
            sb.append(sep).append("_stream_fields=").append(urlEncode(streamFields));
        }

        return sb.toString();
    }

    /**
     * Builds the effective {@code _stream_fields} value. When a {@code storageQualifier} is present the
     * {@code instance} field (written into every log line) is appended so VictoriaLogs keys streams on it,
     * keeping several info bases that share a {@code databaseName} in distinct streams.
     */
    private static String resolveStreamFields(VictoriaLogsStorageSettings settings) {
        String configured = settings.getStreamFields() != null ? settings.getStreamFields().trim() : "";
        String qualifier = settings.getStorageQualifier();
        if (qualifier == null || qualifier.isBlank()) {
            return configured;
        }
        if (configured.isEmpty()) {
            return "instance";
        }
        // Avoid duplicating "instance" if the user already declared it.
        boolean present = java.util.Arrays.stream(configured.split(","))
                .map(String::trim)
                .anyMatch("instance"::equals);
        return present ? configured : configured + ",instance";
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
