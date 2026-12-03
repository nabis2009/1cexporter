package com.onec.log.exporter.alloy;

import com.onec.log.core.util.UrlUtils;
import com.onec.log.exporter.auth.AbstractHttpStorage;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsPartialSuccess;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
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

    /** Cap on how much of an error response body reaches the log. */
    private static final int MAX_BODY_LOG_CHARS = 512;
    /** Bytes of hex shown when an error body is not printable text. */
    private static final int HEX_PREVIEW_BYTES = 64;

    /**
     * Strict UTF-8 decoder: it must reject malformed input so {@link #describeBody(byte[])} can tell
     * text from binary. {@code new String(bytes, UTF_8)} silently substitutes U+FFFD instead, which
     * would render every protobuf body as mojibake.
     */
    private static final ThreadLocal<CharsetDecoder> UTF_8_STRICT = ThreadLocal.withInitial(
            () -> StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT));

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
        AlloyConnection connection = connectionManager.getClient();
        return handleResponseWithMdc(sendPayload(connection, entities),
                (response, ex) -> handleResponse(response, ex, entities, attempt, connection));
    }

    private CompletableFuture<HttpResponse<byte[]>> sendPayload(@Nullable AlloyConnection connection,
                                                                List<EventLogItem> entities) {
        if (connection == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("HTTP client is not connected"));
        }

        try {
            byte[] payload = OtlpPayloadBuilder.buildPayload(entities, databaseName, resourceAttributes);

            byte[] body = gzipEnabled ? OtlpPayloadBuilder.compressGzip(payload) : payload;

            String pushUrl = UrlUtils.join(connection.node().getHost(), OTLP_LOGS_PATH);

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(pushUrl))
                    .timeout(effectiveRequestTimeout(connection.node().getResponseTimeout()))
                    .header("Content-Type", CONTENT_TYPE_PROTOBUF)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));

            if (gzipEnabled) {
                requestBuilder.header("Content-Encoding", "gzip");
            }

            AlloyAuthUtils.addAuthentication(requestBuilder, connection.node());

            return connection.httpClient().sendAsync(requestBuilder.build(),
                    HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<Void> handleResponse(HttpResponse<byte[]> response, Throwable ex,
                                                     List<EventLogItem> entities, int attempt,
                                                     @Nullable AlloyConnection connection) {
        if (ex != null) {
            logger.error("Failed to send payload to Alloy (Attempt {}/{}): {}",
                    attempt + 1, maximumRetries + 1, ex.getMessage());
            return retryWithStrategy(entities, attempt, ex, connection);
        }

        int statusCode = response.statusCode();

        if (statusCode == HTTP_OK) {
            recordPartialSuccess(response, entities.size());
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
                    statusCode, describeBody(response.body()), entities.size());
            return CompletableFuture.failedFuture(
                    new AlloyStorageException("Non-retryable client error: " + statusCode, false));
        }

        if (logger.isErrorEnabled()) {
            logger.error("Unexpected response {} from Alloy: {}",
                    statusCode, describeBody(response.body()));
        }
        return retryWithStrategy(entities, attempt,
                new AlloyStorageException("Unexpected HTTP status: " + statusCode), connection);
    }

    /**
     * Inspects an accepted OTLP response for {@code partial_success} and counts any rejected records.
     *
     * <p>A 200 does not mean the collector kept everything: OTLP lets it accept the request and reject
     * individual records. Until now the body was decoded as a string and discarded, so those rejections
     * were invisible.
     *
     * <p><strong>The batch still completes successfully.</strong> OTLP does not say <em>which</em>
     * records were rejected, so failing would replay every accepted record alongside them — and because
     * these are data rejections (malformed timestamp, oversized attribute), the replay would be
     * rejected identically, forever. The rejected records are a real loss; they are surfaced through
     * {@code onec.log.events.rejected} and an ERROR line instead of a spill loop that never drains.
     *
     * <p>Never throws: a collector that is fine but replies oddly must not fail a write that succeeded.
     */
    private void recordPartialSuccess(HttpResponse<byte[]> response, int batchSize) {
        byte[] body = response.body();
        if (body == null || body.length == 0 || !looksLikeProtobuf(response)) {
            logger.debug("{} items sent to Alloy", batchSize);
            return;
        }

        try {
            ExportLogsServiceResponse parsed = ExportLogsServiceResponse.parseFrom(body);
            if (!parsed.hasPartialSuccess()) {
                logger.debug("{} items sent to Alloy", batchSize);
                return;
            }

            ExportLogsPartialSuccess partial = parsed.getPartialSuccess();
            long rejected = partial.getRejectedLogRecords();
            String message = partial.getErrorMessage();

            if (rejected <= 0) {
                if (message != null && !message.isEmpty()) {
                    // Per the OTLP spec this is advisory (e.g. a deprecated field), not a failure.
                    logger.warn("Alloy accepted all {} items with a warning: {}", batchSize, message);
                } else {
                    logger.debug("{} items sent to Alloy", batchSize);
                }
                return;
            }

            // Clamp only what feeds the counter; the raw value is logged so a nonsensical response is
            // still diagnosable.
            int counted = (int) Math.min(rejected, batchSize);
            logger.error("Alloy rejected {} of {} log records (unrecoverable, not retried): {}",
                    rejected, batchSize, message);
            if (metrics != null) {
                metrics.recordRejected(STORAGE_TYPE, counted);
            }
        } catch (Exception e) {
            // Includes InvalidProtocolBufferException. A proxy answering 200 with its own body is
            // indistinguishable from a collector that sent none, and both counted as success before
            // this change — do not regress a working deployment into a spill loop.
            logger.warn("Could not parse the OTLP response from Alloy ({} items assumed accepted): {}",
                    batchSize, e.getMessage());
        }
    }

    /**
     * Whether the response body should be parsed as protobuf.
     *
     * <p>Allow-by-default on purpose: the OTLP spec requires the header, but collectors and proxies
     * routinely answer 200 with no {@code Content-Type} at all, and skipping those would turn this
     * whole check into a silent no-op. Only an explicitly foreign type (HTML, JSON) is skipped —
     * protobuf happily parses such a body as unknown fields and would report a bogus zero.
     *
     * <p>Matching is on the media type with parameters stripped, case-insensitively, so both
     * {@code application/x-protobuf; charset=utf-8} and {@code application/protobuf} are accepted.
     */
    private static boolean looksLikeProtobuf(HttpResponse<byte[]> response) {
        return response.headers().firstValue("Content-Type")
                .map(value -> {
                    int semicolon = value.indexOf(';');
                    String mediaType = (semicolon >= 0 ? value.substring(0, semicolon) : value).trim();
                    return mediaType.toLowerCase(Locale.ROOT).contains("protobuf");
                })
                .orElse(true);
    }

    /**
     * Renders a response body for a log line.
     *
     * <p>Error responses from collectors and proxies are text or JSON, so those stay readable; a
     * protobuf body degrades to a hex prefix rather than mojibake. Only called on non-200 paths — the
     * success path goes straight to {@code parseFrom} without materialising a string.
     */
    static String describeBody(byte[] body) {
        if (body == null || body.length == 0) {
            return "<empty>";
        }
        try {
            String decoded = UTF_8_STRICT.get().decode(ByteBuffer.wrap(body)).toString();
            for (int i = 0; i < decoded.length(); i++) {
                char c = decoded.charAt(i);
                if (c < 0x20 && c != '\t' && c != '\r' && c != '\n') {
                    return hexPreview(body);
                }
            }
            return decoded.length() <= MAX_BODY_LOG_CHARS
                    ? decoded
                    : decoded.substring(0, MAX_BODY_LOG_CHARS) + "…(" + body.length + " bytes)";
        } catch (CharacterCodingException _) {
            return hexPreview(body);
        }
    }

    private static String hexPreview(byte[] body) {
        int previewLength = Math.min(HEX_PREVIEW_BYTES, body.length);
        return "<binary, " + body.length + " bytes: "
                + HexFormat.of().formatHex(body, 0, previewLength) + ">";
    }
}
