package com.onec.log.exporter.loki;

import com.onec.log.core.util.UrlUtils;
import com.onec.log.exporter.auth.AbstractHttpStorage;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Loki Push API storage implementation for event log export.
 *
 * <p>Implements {@link com.onec.log.core.EventLogWriter} and {@link com.onec.log.core.EventLogPositionReader} using
 * Java's HttpClient with virtual threads for high-throughput HTTP POST operations
 * to Grafana Loki's Push API endpoint ({@code /loki/api/v1/push}).
 *
 * <p>Features:
 * <ul>
 *   <li>HTTP POST JSON payloads to Loki Push API endpoint</li>
 *   <li>Snappy and GZIP compression support for payload optimization</li>
 *   <li>Multi-tenancy via X-Scope-OrgID header</li>
 *   <li>CircuitBreaker for fault tolerance</li>
 *   <li>Exponential backoff retry with 429 rate limiting support</li>
 *   <li>Virtual threads for async I/O</li>
 *   <li>File-based cursor storage via {@link LogstashCursorStorage}</li>
 *   <li>SSL/TLS support with certificate verification control</li>
 *   <li>NONE, BASIC, and BEARER authentication</li>
 * </ul>
 *
 * <h2>At-Least-Once Delivery Semantics</h2>
 *
 * <p>This implementation provides <strong>at-least-once</strong> delivery with the following
 * known limitations:
 *
 * <ul>
 *   <li><strong>No transactional guarantee between HTTP POST and cursor save.</strong>
 *       If the process crashes after a successful HTTP POST but before the cursor position
 *       is persisted to the file, the same batch will be re-sent on restart, resulting in
 *       duplicate events in Loki.</li>
 *   <li><strong>Cursor save failures are non-fatal.</strong> If the cursor file cannot be
 *       written (e.g., disk full, permission denied), the export operation still succeeds
 *       and the circuit breaker remains unaffected. However, the next restart will re-read
 *       events from the last successfully saved cursor position.</li>
 * </ul>
 */
@SuppressWarnings("java:S1075") // Loki API paths are fixed protocol endpoints, not user-configurable URIs
public class LokiStorage extends AbstractHttpStorage<LokiNode, LokiStorage.LokiConnection> {

    private static final String STORAGE_TYPE = "loki";
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final String CONTENT_TYPE_PROTOBUF = "application/x-protobuf";
    private static final String PUSH_API_PATH = "/loki/api/v1/push";
    private static final String READY_PATH = "/ready";
    private static final int HTTP_NO_CONTENT = 204;

    record LokiConnection(HttpClient httpClient, LokiNode node) {}

    private final String databaseName;
    private final String storageQualifier;
    private final String tenantId;
    private final CompressionType compressionType;
    private final PayloadFormat payloadFormat;
    private final int maxLineBytes;
    private final int maxBatchBytes;

    /**
     * Creates a LokiStorage with the given settings.
     *
     * @param settings the storage configuration; must not be null
     * @param cursorFilePath the path for cursor file storage; must not be null
     */
    public LokiStorage(LokiStorageSettings settings, Path cursorFilePath) {
        this(settings, cursorFilePath, null, null);
    }

    /**
     * Creates a LokiStorage with the given settings and logger.
     *
     * @param settings the storage configuration; must not be null
     * @param cursorFilePath the path for cursor file storage; must not be null
     * @param logger the logger to use; if null, a default logger is created
     */
    public LokiStorage(LokiStorageSettings settings, Path cursorFilePath, Logger logger) {
        this(settings, cursorFilePath, logger, null);
    }

    /**
     * Creates a LokiStorage with all configuration options.
     *
     * @param settings the storage configuration; must not be null
     * @param cursorFilePath the path for cursor file storage; must not be null
     * @param logger the logger to use; if null, a default logger is created
     * @param metrics the metrics collector; may be null
     */
    public LokiStorage(LokiStorageSettings settings, Path cursorFilePath,
                       Logger logger, ExportMetrics metrics) {
        super(settings, settings.getNodes(),
                new CursorConfig(cursorFilePath, settings.getCursorRetryAttempts(), settings.getCursorRetryDelayMs()),
                logger, metrics, settings.getBatchTimeout());

        this.databaseName = settings.getDatabaseName();
        this.storageQualifier = settings.getStorageQualifier();
        this.tenantId = settings.getTenantId();
        this.compressionType = resolveCompressionType(settings, logger);
        this.payloadFormat = settings.getPayloadFormat();
        this.maxLineBytes = settings.getMaxLineBytes();
        this.maxBatchBytes = settings.getMaxBatchBytes();
    }

    /**
     * Internal constructor for testing purposes.
     */
    protected LokiStorage(LokiStorageSettings settings,
                          LogstashCursorStorage cursorStorage,
                          Logger logger,
                          ExportMetrics metrics,
                          HttpClient httpClient,
                          LokiNode activeNode) {
        super(settings, settings.getNodes(),
                new TestConnectionParams<>(cursorStorage, httpClient, activeNode),
                logger, metrics, settings.getBatchTimeout());

        this.databaseName = settings.getDatabaseName();
        this.storageQualifier = settings.getStorageQualifier();
        this.tenantId = settings.getTenantId();
        this.compressionType = resolveCompressionType(settings, logger);
        this.payloadFormat = settings.getPayloadFormat();
        this.maxLineBytes = settings.getMaxLineBytes();
        this.maxBatchBytes = settings.getMaxBatchBytes();
    }

    private static CompressionType resolveCompressionType(LokiStorageSettings settings, Logger log) {
        if (settings.getPayloadFormat() == PayloadFormat.PROTOBUF) {
            return CompressionType.SNAPPY;
        }
        if (settings.getCompressionType() == CompressionType.SNAPPY) {
            Logger resolved = log != null ? log : LoggerFactory.getLogger(LokiStorage.class);
            resolved.warn("Snappy block compression is not compatible with Loki JSON Push API; falling back to GZIP");
            return CompressionType.GZIP;
        }
        return settings.getCompressionType();
    }

    @Override
    protected String getStorageType() {
        return STORAGE_TYPE;
    }

    @Override
    protected String getHealthCheckPath() {
        return READY_PATH;
    }

    @Override
    protected boolean isSuccessfulStatusCode(int statusCode) {
        return statusCode == HTTP_OK || statusCode == HTTP_NO_CONTENT;
    }

    @Override
    protected CompletableFuture<Void> doSendAsync(List<EventLogItem> entities, int attempt) {
        List<List<EventLogItem>> chunks = LokiPayloadUtils.splitIntoByteBoundedChunks(
                entities, maxBatchBytes, maxLineBytes);
        if (chunks.size() == 1) {
            return sendPayloadAsync(chunks.getFirst(), attempt);
        }
        return sendChunksSequentially(chunks, 0, attempt);
    }

    private CompletableFuture<Void> sendChunksSequentially(List<List<EventLogItem>> chunks,
                                                           int index, int firstAttempt) {
        int chunkAttempt = index == 0 ? firstAttempt : 0;
        CompletableFuture<Void> current = sendPayloadAsync(chunks.get(index), chunkAttempt);
        if (index + 1 >= chunks.size()) {
            return current;
        }
        return current.thenCompose(_ -> sendChunksSequentially(chunks, index + 1, 0));
    }

    @Override
    protected HttpClient newHttpClientForNode(LokiNode node) {
        return createHttpClient(node);
    }

    HttpClient createHttpClient(LokiNode node) {
        return LokiAuthUtils.createHttpClient(node, node.getConnectTimeout(), executor);
    }

    @Override
    protected LokiConnection createConnection(HttpClient client, LokiNode node) {
        return new LokiConnection(client, node);
    }

    @Override
    protected HttpClient getHttpClient(LokiConnection connection) {
        return connection.httpClient();
    }

    @Override
    protected Duration getConnectTimeout(LokiNode node) {
        return node.getConnectTimeout();
    }

    @Override
    protected RuntimeException createStorageException(String message) {
        return new LokiStorageException(message);
    }

    @Override
    protected RuntimeException createStorageException(String message, Throwable cause) {
        return new LokiStorageException(message, cause);
    }

    private CompletableFuture<Void> sendPayloadAsync(List<EventLogItem> entities, int attempt) {
        LokiConnection connection = connectionManager.getClient();
        return handleResponseWithMdc(sendPayload(connection, entities),
                (response, ex) -> handleResponse(response, ex, entities, attempt, connection));
    }

    private CompletableFuture<HttpResponse<String>> sendPayload(@Nullable LokiConnection connection,
                                                                List<EventLogItem> entities) {
        if (connection == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("HTTP client is not connected"));
        }

        try {
            byte[] body;
            String contentType;
            String contentEncoding;

            if (payloadFormat == PayloadFormat.PROTOBUF) {
                body = LokiProtoPayloadBuilder.buildCompressedProtobufPayload(
                        entities, databaseName, storageQualifier, maxLineBytes);
                contentType = CONTENT_TYPE_PROTOBUF;
                contentEncoding = "snappy";
            } else {
                body = LokiPayloadBuilder.buildCompressedPushPayload(
                        entities, databaseName, storageQualifier, compressionType, maxLineBytes);
                contentType = CONTENT_TYPE_JSON;
                contentEncoding = switch (compressionType) {
                    case SNAPPY -> "snappy";
                    case GZIP -> "gzip";
                    case NONE -> null;
                };
            }

            String pushUrl = UrlUtils.join(connection.node().getHost(), PUSH_API_PATH);

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(pushUrl))
                    .timeout(effectiveRequestTimeout(connection.node().getResponseTimeout()))
                    .header("Content-Type", contentType)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));

            if (contentEncoding != null) {
                requestBuilder.header("Content-Encoding", contentEncoding);
            }

            LokiAuthUtils.addAuthentication(requestBuilder, connection.node());
            LokiAuthUtils.addTenantHeader(requestBuilder, connection.node(), tenantId);

            return connection.httpClient().sendAsync(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<Void> handleResponse(HttpResponse<String> response, Throwable ex,
                                                     List<EventLogItem> entities, int attempt,
                                                     @Nullable LokiConnection connection) {
        if (ex != null) {
            logger.error("Failed to send payload to Loki (Attempt {}/{}): {}",
                    attempt + 1, maximumRetries + 1, ex.getMessage());
            return retryWithStrategy(entities, attempt, ex, connection);
        }

        int statusCode = response.statusCode();

        if (isSuccessfulStatusCode(statusCode)) {
            logger.debug("{} items sent to Loki", entities.size());
            return CompletableFuture.completedFuture(null);
        }

        if (statusCode == HTTP_TOO_MANY_REQUESTS || statusCode == HTTP_SERVICE_UNAVAILABLE) {
            logger.warn("Rate limited ({}) from Loki, will retry with backoff", statusCode);
            return retryWithStrategy(entities, attempt,
                    new LokiStorageException("Rate limited: " + statusCode), false,
                    retryAfter(response).orElse(null));
        }

        if (isNonRetryableClientError(statusCode)) {
            logger.error("Non-retryable client error {} from Loki: {}. Batch of {} items will be "
                            + "spilled if enabled (not retried; circuit breaker unaffected).",
                    statusCode, response.body(), entities.size());
            return CompletableFuture.failedFuture(
                    new LokiStorageException("Non-retryable client error: " + statusCode, false));
        }

        if (logger.isErrorEnabled()) {
            logger.error("Unexpected response {} from Loki: {}",
                    statusCode, response.body());
        }
        return retryWithStrategy(entities, attempt,
                new LokiStorageException("Unexpected HTTP status: " + statusCode), connection);
    }
}
