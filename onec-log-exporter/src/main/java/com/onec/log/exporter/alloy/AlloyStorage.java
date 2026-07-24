package com.onec.log.exporter.alloy;

import com.onec.log.exporter.auth.AbstractHttpStorage;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Alloy OTLP HTTP storage implementation for event log export.
 *
 * <p>Implements {@link com.onec.log.core.EventLogWriter} and {@link com.onec.log.core.EventLogPositionReader} using
 * Java's HttpClient with virtual threads for high-throughput HTTP POST operations
 * to Grafana Alloy's OTLP endpoint ({@code /v1/logs}).
 *
 * <p>Features:
 * <ul>
 *   <li>HTTP POST protobuf payloads to OTLP HTTP endpoint</li>
 *   <li>GZIP compression support</li>
 *   <li>CircuitBreaker for fault tolerance</li>
 *   <li>Exponential backoff retry with 429 rate limiting support</li>
 *   <li>Virtual threads for async I/O</li>
 *   <li>File-based cursor storage via {@link LogstashCursorStorage}</li>
 *   <li>SSL/TLS support with certificate verification control</li>
 *   <li>NONE, BASIC, and BEARER authentication</li>
 *   <li>Custom OTLP resource attributes</li>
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
 *       duplicate events in Alloy/OTLP endpoint.</li>
 *   <li><strong>Cursor save failures are non-fatal.</strong> If the cursor file cannot be
 *       written (e.g., disk full, permission denied), the export operation still succeeds
 *       and the circuit breaker remains unaffected. However, the next restart will re-read
 *       events from the last successfully saved cursor position.</li>
 * </ul>
 */
public class AlloyStorage extends AbstractHttpStorage<AlloyNode, AlloyStorage.AlloyConnection> {

    private static final String STORAGE_TYPE = "alloy";
    private static final String CONTENT_TYPE_PROTOBUF = "application/x-protobuf";
    private static final String OTLP_LOGS_PATH = "/v1/logs";

    record AlloyConnection(HttpClient httpClient, AlloyNode node) {}

    private final String databaseName;
    private final boolean gzipEnabled;
    private final Map<String, String> resourceAttributes;

    /**
     * Creates an AlloyStorage with the given settings.
     *
     * @param settings the storage configuration; must not be null
     * @param cursorFilePath the path for cursor file storage; must not be null
     */
    public AlloyStorage(AlloyStorageSettings settings, Path cursorFilePath) {
        this(settings, cursorFilePath, null, null);
    }

    /**
     * Creates an AlloyStorage with all configuration options.
     *
     * @param settings the storage configuration; must not be null
     * @param cursorFilePath the path for cursor file storage; must not be null
     * @param logger the logger to use; if null, a default logger is created
     * @param metrics the metrics collector; may be null
     */
    public AlloyStorage(AlloyStorageSettings settings, Path cursorFilePath,
                        Logger logger, ExportMetrics metrics) {
        super(settings, settings.getNodes(),
                new CursorConfig(cursorFilePath, settings.getCursorRetryAttempts(), settings.getCursorRetryDelayMs()),
                logger, metrics, settings.getBatchTimeout());

        this.databaseName = settings.getDatabaseName();
        this.gzipEnabled = settings.isGzipEnabled();
        this.resourceAttributes = buildResourceAttributes(settings);
    }

    /**
     * Internal constructor for testing purposes.
     */
    protected AlloyStorage(AlloyStorageSettings settings,
                           LogstashCursorStorage cursorStorage,
                           Logger logger,
                           ExportMetrics metrics,
                           HttpClient httpClient,
                           AlloyNode activeNode) {
        super(settings, settings.getNodes(),
                new TestConnectionParams<>(cursorStorage, httpClient, activeNode),
                logger, metrics, settings.getBatchTimeout());

        this.databaseName = settings.getDatabaseName();
        this.gzipEnabled = settings.isGzipEnabled();
        this.resourceAttributes = buildResourceAttributes(settings);
    }

    /**
     * Merges configured resource attributes with the per-exporter isolation discriminator. When a
     * {@code storageQualifier} is present it is exposed as {@code service.instance.id} (OTel convention)
     * and {@code onec.storage.id}, so several info bases that share a {@code databaseName} on the same
     * Alloy/OTLP backend produce distinct resources instead of merging.
     */
    private static Map<String, String> buildResourceAttributes(AlloyStorageSettings settings) {
        Map<String, String> attrs = settings.getResourceAttributes() != null
                ? new HashMap<>(settings.getResourceAttributes())
                : new HashMap<>();
        String qualifier = settings.getStorageQualifier();
        if (qualifier != null && !qualifier.isBlank()) {
            attrs.putIfAbsent("service.instance.id", qualifier);
            attrs.put("onec.storage.id", qualifier);
        }
        return Map.copyOf(attrs);
    }

    @Override
    protected String getStorageType() {
        return STORAGE_TYPE;
    }

    @Override
    protected String getHealthCheckPath() {
        return OTLP_LOGS_PATH;
    }

    @Override
    protected boolean isSuccessfulStatusCode(int statusCode) {
        // OTLP receiver returns 405 for GET on /v1/logs — this confirms the endpoint is running
        return statusCode == HTTP_OK || statusCode == 405;
    }

    @Override
    protected CompletableFuture<Void> doSendAsync(List<EventLogItem> entities, int attempt) {
        return sendPayloadAsync(entities, attempt);
    }

    @Override
    protected HttpClient newHttpClientForNode(AlloyNode node) {
        return createHttpClient(node);
    }

    HttpClient createHttpClient(AlloyNode node) {
        return AlloyAuthUtils.createHttpClient(node, node.getConnectTimeout(), executor);
    }

    @Override
    protected AlloyConnection createConnection(HttpClient client, AlloyNode node) {
        return new AlloyConnection(client, node);
    }

    @Override
    protected HttpClient getHttpClient(AlloyConnection connection) {
        return connection.httpClient();
    }

    @Override
    protected Duration getConnectTimeout(AlloyNode node) {
        return node.getConnectTimeout();
    }

    @Override
    protected RuntimeException createStorageException(String message) {
        return new AlloyStorageException(message);
    }

    @Override
    protected RuntimeException createStorageException(String message, Throwable cause) {
        return new AlloyStorageException(message, cause);
    }

    private CompletableFuture<Void> sendPayloadAsync(List<EventLogItem> entities, int attempt) {
        return sendPayload(entities)
                .handle((response, ex) -> handleResponse(response, ex, entities, attempt))
                .thenCompose(f -> f);
    }

    private CompletableFuture<HttpResponse<String>> sendPayload(List<EventLogItem> entities) {
        AlloyConnection connection = connectionManager.getClient();

        if (connection == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("HTTP client is not connected"));
        }

        try {
            byte[] payload = OtlpPayloadBuilder.buildPayload(entities, databaseName, resourceAttributes);

            byte[] body = gzipEnabled ? OtlpPayloadBuilder.compressGzip(payload) : payload;

            String pushUrl = connection.node().getHost() + OTLP_LOGS_PATH;

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(pushUrl))
                    .timeout(batchTimeout)
                    .header("Content-Type", CONTENT_TYPE_PROTOBUF)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));

            if (gzipEnabled) {
                requestBuilder.header("Content-Encoding", "gzip");
            }

            AlloyAuthUtils.addAuthentication(requestBuilder, connection.node());

            return connection.httpClient().sendAsync(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<Void> handleResponse(HttpResponse<String> response, Throwable ex,
                                                     List<EventLogItem> entities, int attempt) {
        if (ex != null) {
            logger.error("Failed to send payload to Alloy (Attempt {}/{}): {}",
                    attempt + 1, maximumRetries + 1, ex.getMessage());
            return retryWithStrategy(entities, attempt, ex, true);
        }

        int statusCode = response.statusCode();

        if (statusCode == HTTP_OK) {
            logger.debug("{} items sent to Alloy", entities.size());
            return CompletableFuture.completedFuture(null);
        }

        if (statusCode == HTTP_TOO_MANY_REQUESTS || statusCode == HTTP_SERVICE_UNAVAILABLE) {
            logger.warn("Rate limited ({}) from Alloy, will retry with backoff", statusCode);
            return retryWithStrategy(entities, attempt,
                    new AlloyStorageException("Rate limited: " + statusCode), false,
                    retryAfter(response).orElse(null));
        }

        if (isNonRetryableClientError(statusCode)) {
            logger.error("Non-retryable client error {} from Alloy: {}. Batch of {} items will be "
                            + "spilled if enabled (not retried; circuit breaker unaffected).",
                    statusCode, response.body(), entities.size());
            return CompletableFuture.failedFuture(
                    new AlloyStorageException("Non-retryable client error: " + statusCode, false));
        }

        if (logger.isErrorEnabled()) {
            logger.error("Unexpected response {} from Alloy: {}",
                    statusCode, response.body());
        }
        return retryWithStrategy(entities, attempt,
                new AlloyStorageException("Unexpected HTTP status: " + statusCode), true);
    }
}
