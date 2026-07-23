package com.onec.log.exporter.auth;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerAware;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.connection.ConnectionManager;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.util.IndexGroupingUtils;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.exporter.util.StorageUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Abstract base class for Bulk API storage backends (Elasticsearch, OpenSearch).
 *
 * <p>Consolidates the common infrastructure shared by both implementations:
 * connection lifecycle, circuit breaker, retry with exponential backoff,
 * batch processing with index rotation, cursor persistence, and graceful shutdown.
 *
 * <p>Subclasses must implement abstract template methods to provide backend-specific
 * behavior: client connection, bulk execution, cursor read/save, and index template creation.
 *
 * @param <N> the node configuration type
 * @param <C> the connected client type
 */
public abstract class AbstractBulkStorage<N extends AbstractStorageNode, C>
        implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter, CircuitBreakerAware {

    protected static final String DEFAULT_CURSOR_INDEX = ".event-log-cursors";
    protected static final String CURSOR_ID = "current_position";
    protected static final String CLIENT_NOT_CONNECTED_MSG = "Client is not connected";

    /** Elasticsearch/OpenSearch hard limit on document {@code _id} length, in bytes. */
    private static final int MAX_DOCUMENT_ID_BYTES = 512;

    protected final Logger logger;
    protected final String eventLogItemsIndex;
    protected final String cursorIndex;
    /** Document {@code _id} of the cursor inside {@link #cursorIndex}; isolates exporters sharing an index. */
    protected final String cursorId;
    /** Per-exporter isolation discriminator (see {@code ExporterKey#storageQualifier()}); {@code null} when absent. */
    protected final String storageQualifier;
    protected final int maximumRetries;
    protected final String separation;
    protected final long retryBaseDelayMs;
    protected final ExportMetrics metrics;
    protected final boolean deterministicIds;

    private final Duration maxRetryTimeout;
    private final List<N> nodes;
    private final AtomicInteger currentNodeIndex = new AtomicInteger(0);
    private final CircuitBreaker circuitBreaker;
    private final ExecutorService executor;
    protected final ConnectionManager<C> connectionManager;
    /** Guards {@link #close()} against concurrent entry — see the javadoc there. */
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public record CursorDoc(String fileName, long endPosition, long lgfEndPosition, long id) {}

    public record BulkItemResult(String id, boolean error, String errorReason) {}

    public record BulkResult(boolean hasErrors, List<BulkItemResult> items) {}

    /**
     * Primary constructor used by both production and test paths.
     *
     * @param settings           storage settings
     * @param nodes              list of nodes
     * @param defaultLoggerClass class for default logger if logger is null
     * @param logger             logger to use; if null, creates from defaultLoggerClass
     * @param metrics            export metrics; may be null
     * @param preConnectedClient pre-connected client for testing; may be null
     */
    protected AbstractBulkStorage(AbstractStorageSettings settings,
                                  List<N> nodes,
                                  Class<?> defaultLoggerClass,
                                  Logger logger,
                                  ExportMetrics metrics,
                                  C preConnectedClient) {
        this.logger = logger != null ? logger : LoggerFactory.getLogger(defaultLoggerClass);
        this.nodes = new ArrayList<>(nodes);
        this.eventLogItemsIndex = fixIndexName(getSettingsIndex(settings).toLowerCase());
        this.cursorIndex = resolveCursorIndex(settings);
        this.storageQualifier = normalizeQualifier(settings.getStorageQualifier());
        this.cursorId = resolveCursorId();
        this.separation = getSettingsSeparation(settings);
        this.maximumRetries = settings.getMaximumRetries();
        this.maxRetryTimeout = settings.getMaxRetryTimeout();
        this.retryBaseDelayMs = settings.getRetryBaseDelayMs();
        this.metrics = metrics;
        this.deterministicIds = getSettingsDeterministicIds(settings);

        checkSettings();

        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.circuitBreaker = CircuitBreaker.builder(getStorageType() + "-storage")
                .failureThreshold(settings.getCircuitBreakerFailureThreshold())
                .waitDurationInOpenState(Duration.ofSeconds(settings.getCircuitBreakerWaitDurationSec()))
                .permittedCallsInHalfOpen(settings.getCircuitBreakerPermittedCallsInHalfOpen())
                .meterRegistry(ExportMetrics.registryOf(metrics))
                .build();

        this.connectionManager = ConnectionManager.<C>builder(getStorageType() + "-storage")
                .connectFactory(() -> connectToNodes(this.nodes, maxRetryTimeout, currentNodeIndex, eventLogItemsIndex))
                .closeAction(this::closeConnectedClient)
                .onConnected(_ -> onClientConnected())
                .closedExceptionSupplier(() -> createStorageException("Storage is closed"))
                .propagateMdc(true)
                .preConnectedClient(preConnectedClient)
                .build();
    }

    // === Abstract template methods ===

    /**
     * Returns the storage type identifier used in logging and metrics (e.g. "elasticsearch", "opensearch").
     */
    protected abstract String getStorageType();

    /**
     * Returns the display name for validation error messages (e.g. "ElasticSearch", "OpenSearch").
     */
    protected abstract String getStorageDisplayName();

    /**
     * Creates a backend-specific storage exception with the given message.
     */
    protected abstract RuntimeException createStorageException(String message);

    /**
     * Creates a backend-specific storage exception with the given message and cause.
     */
    protected abstract RuntimeException createStorageException(String message, Throwable cause);

    /**
     * Connects to nodes and returns a connected client.
     */
    protected abstract C connectToNodes(List<N> nodes, Duration maxRetryTimeout,
                                                        AtomicInteger nodeIndex, String indexName);

    /**
     * Closes a connected client, releasing all resources.
     */
    protected abstract void closeConnectedClient(C client);

    /**
     * Called under connection lock after a new client is connected.
     * Typically used to ensure index templates exist.
     */
    protected abstract void onClientConnected();

    /**
     * Executes a bulk operation for the given batch.
     *
     * @param connected the connected client
     * @param batch     the index batch to write
     * @return a future completing with the bulk result
     */
    protected abstract CompletableFuture<BulkResult> executeBulk(C connected, IndexBatch batch);

    /**
     * Reads the cursor position from the backend.
     *
     * @param connected   the connected client
     * @param cursorIdx   the cursor index name
     * @param cursorId    the cursor document ID
     * @return a future completing with the position, or null if not found
     */
    protected abstract CompletableFuture<EventLogPosition> doReadPosition(C connected,
                                                                          String cursorIdx, String cursorId);

    /**
     * Saves the cursor position to the backend.
     *
     * @param connected the connected client
     * @param cursorIdx the cursor index name
     * @param cursorId  the cursor document ID
     * @param doc       the cursor document to save
     * @return a future completing when the save is done
     */
    protected abstract CompletableFuture<Void> doSavePosition(C connected,
                                                               String cursorIdx, String cursorId, CursorDoc doc);

    /**
     * Sanitizes an index name by replacing forbidden characters and stripping leading special characters.
     */
    protected abstract String fixIndexName(String name);

    /**
     * Returns the index name from settings (backend-specific settings type).
     */
    protected abstract String getSettingsIndex(AbstractStorageSettings settings);

    /**
     * Returns the cursor index from settings, or null/blank if not set.
     */
    protected abstract String getSettingsCursorIndex(AbstractStorageSettings settings);

    /**
     * Returns the separation strategy from settings.
     */
    protected abstract String getSettingsSeparation(AbstractStorageSettings settings);

    /**
     * Returns whether deterministic document IDs are enabled in settings.
     *
     * <p>When {@code true}, {@link #maybeDocumentId(EventLogItem)} returns a deterministic
     * id derived from {@code (fileName, endPosition)}; otherwise it returns {@code null}
     * and subclasses should let the backend auto-generate the document id.
     */
    protected abstract boolean getSettingsDeterministicIds(AbstractStorageSettings settings);

    // === Final implementations ===

    /**
     * Writes event log data to the storage backend.
     *
     * <p><strong>Important:</strong> Despite returning a {@code CompletableFuture}, this method
     * <em>blocks the calling thread</em> until the write completes. The blocking is required
     * because {@link CircuitBreaker#execute} expects a synchronous callable. The returned future
     * is always already-completed (either successfully or exceptionally).
     *
     * <p>Callers should be aware that this is effectively a synchronous operation wrapped in a
     * {@code CompletableFuture} for API compatibility with {@link EventLogWriter}.
     */
    @Override
    public final CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
        if (entities == null || entities.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        if (connectionManager.isClosed()) {
            return CompletableFuture.failedFuture(createStorageException("Storage is closed"));
        }

        try {
            circuitBreaker.execute(() -> {
                connectionManager.connectIfNeeded().thenCompose(_ -> {
                    List<IndexBatch> data = IndexGroupingUtils.groupByDateTimeSeparation(
                            entities, eventLogItemsIndex, separation);
                    return processBatches(data, 0, 0);
                }).join();
                return null;
            });
            return CompletableFuture.completedFuture(null);
        } catch (CircuitBreakerOpenException e) {
            logger.warn("Circuit breaker is open, rejecting write of {} items", entities.size());
            return CompletableFuture.failedFuture(e);
        } catch (CompletionException e) {
            return CompletableFuture.failedFuture(e.getCause() != null ? e.getCause() : e);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override
    public final CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        return connectionManager.connectIfNeeded().thenCompose(_ -> {
            var connected = connectionManager.getClient();
            if (connected == null) {
                return CompletableFuture.failedFuture(new IllegalStateException(CLIENT_NOT_CONNECTED_MSG));
            }
            return doReadPosition(connected, cursorIndex, cursorId).thenCompose(position -> {
                // Upgrade migration: a pre-2.5 deployment stored the cursor under the fixed legacy id.
                // If the qualified cursor doc is absent, fall back once to the legacy id so the cursor
                // continues from where it was instead of re-reading the whole log from scratch.
                if (position != null || cursorId.equals(CURSOR_ID)) {
                    return CompletableFuture.completedFuture(position);
                }
                logger.info("No cursor under id '{}' in {}; checking legacy cursor '{}' for migration",
                        cursorId, cursorIndex, CURSOR_ID);
                return doReadPosition(connected, cursorIndex, CURSOR_ID);
            });
        });
    }

    /**
     * Closes the storage. Idempotent: repeat calls return immediately.
     *
     * <p>Mirrors {@code AbstractHttpStorage#close()}. The guard exists for concurrent,
     * not sequential, calls: {@code EventLogExporter} closes the writer on a separate
     * thread with a time budget and hands control back once that budget expires, so a
     * second closer can enter while the first is still inside. Without the guard two
     * threads would race in {@code CircuitBreaker.close()}, which iterates a plain list
     * and then clears it, and the second would block in {@code executor.close()} until
     * in-flight sends finish.
     *
     * <p>Consequence for the second caller: a returned {@code close()} no longer means
     * the resources are already closed.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            connectionManager.close();
        } finally {
            try {
                executor.close();
            } finally {
                circuitBreaker.close();
            }
        }
    }

    @Override
    public CircuitBreaker.State getCircuitBreakerState() {
        return circuitBreaker.getState();
    }

    // === Protected helpers ===

    /**
     * Returns the configured max retry timeout duration.
     */
    protected Duration getMaxRetryTimeout() {
        return maxRetryTimeout;
    }

    /**
     * Returns a deterministic document id when {@link #deterministicIds} is enabled,
     * otherwise {@code null}. Subclasses should call this in their bulk-build hot path
     * and skip {@code .id(...)} on the backend index operation when the result is
     * {@code null}, allowing the backend to auto-generate the document id (which is
     * faster but does not provide exactly-once dedup on retry).
     */
    protected final String maybeDocumentId(EventLogItem entity) {
        return deterministicIds ? generateDocumentId(entity) : null;
    }

    /**
     * Generates a deterministic document ID for deduplication.
     *
     * <p>Fast path: when {@code fileName} already consists of valid identifier characters
     * (typical for {@code .lgp} files such as {@code 20250829000000.lgp}), the result is
     * built via direct string concatenation without sanitisation. Slow path: per-character
     * copy with replacement of invalid characters by underscore.
     *
     * <p><strong>Cross-database isolation:</strong> when a {@link #storageQualifier} is present the id is
     * prefixed with it, so two info bases that share a {@code databaseName} (hence the same index) get
     * distinct ids for the same {@code (fileName, endPosition)} and no longer overwrite each other.
     * Without a qualifier the legacy {@code fileName_endPosition} form is kept for backward compatibility.
     *
     * <p><strong>Upgrade note:</strong> enabling the qualifier changes the id format, so documents written
     * by a pre-2.5 build (no prefix) are not deduplicated against new ones. With cursor migration in place
     * events are not re-read, so duplicates are limited to the release boundary; a reindex removes them.
     */
    protected String generateDocumentId(EventLogItem entity) {
        String fileName = entity.getFileName();
        long endPosition = entity.getEndPosition();
        String base;
        if (isValidIdString(fileName)) {
            base = fileName + '_' + endPosition;
        } else {
            var sb = new StringBuilder(fileName.length() + 20);
            for (int i = 0; i < fileName.length(); i++) {
                char c = fileName.charAt(i);
                sb.append(isValidIdChar(c) ? c : '_');
            }
            sb.append('_').append(endPosition);
            base = sb.toString();
        }
        if (storageQualifier == null) {
            return base;
        }
        String id = storageQualifier + '_' + base;
        // Guard the ES/OS 512-byte _id limit for pathologically long file names: fall back to a
        // deterministic hash so retries still produce the same (deduplicating) id.
        if (id.length() > MAX_DOCUMENT_ID_BYTES) {
            return storageQualifier + '_' + sha256Hex(base);
        }
        return id;
    }

    private static boolean isValidIdString(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!isValidIdChar(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidIdChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '-';
    }

    // === Private implementation ===

    @Override
    public final CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
        if (position == null) {
            return CompletableFuture.completedFuture(null);
        }
        CursorDoc doc = new CursorDoc(
                position.getFileName(),
                position.getEndPosition(),
                position.getLgfEndPosition(),
                position.getId()
        );
        return connectionManager.connectIfNeeded().thenCompose(_ -> {
            var connected = connectionManager.getClient();
            if (connected == null) {
                return CompletableFuture.failedFuture(new IllegalStateException(CLIENT_NOT_CONNECTED_MSG));
            }
            return doSavePosition(connected, cursorIndex, cursorId, doc);
        });
    }

    private CompletableFuture<Void> processBatches(List<IndexBatch> data, int index, int attempt) {
        if (index >= data.size()) {
            return CompletableFuture.completedFuture(null);
        }

        IndexBatch item = data.get(index);

        var connected = connectionManager.getClient();
        if (connected == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(CLIENT_NOT_CONNECTED_MSG));
        }

        return executeBulk(connected, item)
                .handle((response, ex) -> handleBulkResponse(response, ex, item, data, index, attempt))
                .thenCompose(f -> f);
    }

    private CompletableFuture<Void> handleBulkResponse(BulkResult response, Throwable ex, IndexBatch item,
                                                        List<IndexBatch> data, int index, int attempt) {
        if (ex != null) {
            logger.error("Failed to write items to {} (Attempt {}/{}) : {}",
                    item.indexName(), attempt + 1, maximumRetries + 1, ex.getMessage());
            return retryWrite(data, index, attempt, ex);
        }

        if (response.hasErrors()) {
            List<EventLogItem> failedItems = extractFailedItems(response, item);
            if (!failedItems.isEmpty()) {
                logger.warn("{} of {} items failed to index to {}, retrying failed items",
                        failedItems.size(), item.entities().size(), item.indexName());

                if (attempt >= maximumRetries) {
                    // Do NOT silently drop. Fail the write so the exporter's spill/retry layer
                    // (FallbackEventLogWriter) can persist the items to disk for later replay,
                    // and so the cursor watermark does not advance past unrecoverable data.
                    logger.error("{} of {} items still failing to index to {} after {} retries; "
                                    + "surfacing failure for spill/replay",
                            failedItems.size(), item.entities().size(), item.indexName(), maximumRetries);
                    return CompletableFuture.failedFuture(createStorageException(String.format(
                            "%d items failed to index to %s after %d retries",
                            failedItems.size(), item.indexName(), maximumRetries)));
                }

                List<IndexBatch> retryData = new ArrayList<>(data);
                retryData.set(index, new IndexBatch(item.indexName(), failedItems));
                long delay = StorageUtils.calculateBackoffDelay(attempt, retryBaseDelayMs,
                        maxRetryTimeout, AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC);
                return StorageUtils.delayedFuture(delay, executor)
                        .thenCompose(_ -> processBatches(retryData, index, attempt + 1));
            }

            logger.debug("{} items were written to {} (all succeeded after partial retry)",
                    item.entities().size(), item.indexName());
            return processBatches(data, index + 1, 0);
        }

        logger.debug("{} items were written to {}", item.entities().size(), item.indexName());
        return processBatches(data, index + 1, 0);
    }

    private List<EventLogItem> extractFailedItems(BulkResult response, IndexBatch item) {
        List<EventLogItem> failedItems = new ArrayList<>();
        List<BulkItemResult> responseItems = response.items();

        for (int i = 0; i < responseItems.size() && i < item.entities().size(); i++) {
            BulkItemResult responseItem = responseItems.get(i);
            if (responseItem.error()) {
                logger.warn("Index error doc {} in {}: {}",
                        responseItem.id(), item.indexName(), responseItem.errorReason());
                failedItems.add(item.entities().get(i));
            }
        }
        return failedItems;
    }

    private CompletableFuture<Void> retryWrite(List<IndexBatch> data, int currentIndex, int attempt, Throwable ex) {
        if (attempt >= maximumRetries) {
            return CompletableFuture.failedFuture(
                    createStorageException("Max retries reached for write operation", ex));
        }

        long delay = StorageUtils.calculateBackoffDelay(attempt, retryBaseDelayMs,
                maxRetryTimeout, AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC);
        return CompletableFuture.runAsync(connectionManager::reconnectOnFailure, executor)
                .thenCompose(_ -> StorageUtils.delayedFuture(delay, executor))
                .thenCompose(_ -> processBatches(data, currentIndex, attempt + 1));
    }

    private void checkSettings() {
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException(getStorageDisplayName() + " hosts are not specified");
        }
        if (eventLogItemsIndex == null || eventLogItemsIndex.isBlank()) {
            throw new IllegalArgumentException(getStorageDisplayName() + " index name is not specified");
        }
    }

    private String resolveCursorIndex(AbstractStorageSettings settings) {
        String customCursorIndex = getSettingsCursorIndex(settings);
        if (customCursorIndex != null && !customCursorIndex.isBlank()) {
            return fixIndexName(customCursorIndex.toLowerCase());
        }
        return DEFAULT_CURSOR_INDEX;
    }

    private static String normalizeQualifier(String qualifier) {
        return (qualifier == null || qualifier.isBlank()) ? null : qualifier;
    }

    /**
     * Resolves the cursor document id. When a {@link #storageQualifier} is present the id embeds it
     * (and the index name for readability) so that several exporters sharing one {@link #cursorIndex}
     * — including several info bases with the same {@code databaseName} writing to the same backend —
     * do not overwrite each other's cursor. With no qualifier the legacy {@link #CURSOR_ID} is kept
     * for backward compatibility (no migration needed).
     */
    private String resolveCursorId() {
        if (storageQualifier == null) {
            return CURSOR_ID;
        }
        return eventLogItemsIndex + "__" + storageQualifier;
    }

    /**
     * Returns the full hex of {@code SHA-256(value)} (64 chars). Used only as a length-bounded,
     * deterministic fallback for over-long document ids so retries still produce a stable id.
     */
    private static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}
