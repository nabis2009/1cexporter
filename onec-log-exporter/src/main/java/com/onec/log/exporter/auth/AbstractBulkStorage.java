package com.onec.log.exporter.auth;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.StorageDestinationResolver;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOwner;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.connection.ConnectionManager;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.exporter.util.IndexGroupingUtils;
import com.onec.log.exporter.util.IndexGroupingUtils.GroupingResult;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.exporter.util.StorageUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import java.util.Locale;
import org.jetbrains.annotations.Nullable;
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
import java.util.concurrent.atomic.AtomicLong;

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
        implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter, CircuitBreakerOwner {

    protected static final String DEFAULT_CURSOR_INDEX = ".event-log-cursors";
    /** HTTP status both backends return when an external-versioned write loses to a newer document. */
    protected static final int HTTP_CONFLICT = 409;
    /** HTTP status both backends return for a cursor read against an index that does not exist yet. */
    protected static final int HTTP_NOT_FOUND = 404;
    /** {@link #httpStatusOf} result for a throwable that carries no backend HTTP status. */
    protected static final int NO_HTTP_STATUS = -1;
    /**
     * Error type both backends report for a read against an index that does not exist —
     * the one 404 that means "there is no cursor yet". See {@link #completeCursorRead}.
     */
    protected static final String INDEX_NOT_FOUND_ERROR_TYPE = "index_not_found_exception";
    /**
     * Consecutive refused cursor writes per WARN — see {@link #completeCursorSave}.
     * Package-private rather than protected so the test in this package can pin the escalation to it.
     */
    static final int CURSOR_CONFLICT_WARN_EVERY = 20;
    protected static final String CURSOR_ID = "current_position";
    protected static final String CLIENT_NOT_CONNECTED_MSG = "Client is not connected";

    /** Elasticsearch/OpenSearch hard limit on document {@code _id} length, in bytes. */
    private static final int MAX_DOCUMENT_ID_BYTES = 512;
    /** Rejections {@link #loggedRejections} remembers: ten fully refused batches of the default portion. */
    private static final int MAX_REMEMBERED_REJECTIONS = 10_000;
    private static final String INDEX_ERROR_LOG = "Index error doc {} in {}: {}";
    private static final String ITEMS_FAILED_LOG =
            "{} of {} items failed to index to {} ({} without per-document attribution)";
    private static final String STILL_FAILING_LOG =
            "{} of {} items still failing to index to {} after {} attempt(s); surfacing failure for spill/replay";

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
    /**
     * Metric tag value for this storage. Resolved the same way the exporter resolves it
     * ({@code StorageDestinationResolver}) so that the counters recorded here join with
     * {@code onec.log.events.lost} and friends. Deriving it from {@link #getStorageDisplayName()}
     * instead would yield a differently-cased string ("Elasticsearch") and the series would silently
     * fail to join.
     */
    protected final String destination = StorageDestinationResolver.resolve(this);
    protected final boolean deterministicIds;

    private final Duration maxRetryTimeout;
    private final List<N> nodes;
    private final AtomicInteger currentNodeIndex = new AtomicInteger(0);
    private final CircuitBreaker circuitBreaker;
    private final ExecutorService executor;
    protected final ConnectionManager<C> connectionManager;
    /** Guards {@link #close()} against concurrent entry — see the javadoc there. */
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** Refused cursor writes since the last accepted one — see {@link #completeCursorSave}. */
    private final AtomicLong consecutiveCursorConflicts = new AtomicLong();
    /**
     * Document rejections already logged at WARN. A batch the backend keeps refusing is written again
     * on every retry attempt and, once spilled, on every replay: without this each pass repeated one
     * WARN per document and an ERROR per batch (issue #112).
     */
    private final RejectionMemory loggedRejections = new RejectionMemory(MAX_REMEMBERED_REJECTIONS);

    public record CursorDoc(String fileName, long endPosition, long lgfEndPosition, long id) {}

    public record BulkItemResult(String id, boolean error, String errorReason) {}

    /**
     * A bulk response reduced to what the retry logic needs.
     *
     * @param hasErrors the backend's top-level {@code errors} flag
     * @param items     per-operation results, positionally aligned with the request; normalised to an
     *                  empty list when the client hands us null, so readers never have to guard it
     */
    public record BulkResult(boolean hasErrors, List<BulkItemResult> items) {
        public BulkResult {
            items = items == null ? List.of() : items;
        }
    }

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
        this.eventLogItemsIndex = fixIndexName(getSettingsIndex(settings).toLowerCase(Locale.ROOT));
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
     * <p><strong>Contract (GitLab #74):</strong> {@code null} means "there is no cursor", never
     * "the cursor could not be read" — the caller starts the export from the beginning of the journal
     * on {@code null}. A failed read must fail the returned future; run it through
     * {@link #completeCursorRead} to get that classification, including the 404 that a not-yet-created
     * cursor index produces.
     *
     * @param connected   the connected client
     * @param cursorIdx   the cursor index name
     * @param cursorId    the cursor document ID
     * @return a future completing with the position, or null if no cursor exists
     */
    protected abstract CompletableFuture<EventLogPosition> doReadPosition(C connected,
                                                                          String cursorIdx, String cursorId);

    /**
     * Saves the cursor position to the backend.
     *
     * <p><strong>Contract (GitLab #50):</strong> the write must be <em>conditional on monotonicity</em> —
     * a document whose {@link CursorDoc#id()} is not newer than the stored one must leave the cursor
     * unchanged. Implementations get that from {@link #externalCursorVersion(CursorDoc)}: writing the
     * position id as the external document version makes the backend itself reject the older write.
     *
     * <p>An in-process guard (the shape {@code LogstashCursorStorage} uses) would not be enough here.
     * {@code CursorWatermarkPersister.persist} bounds each attempt with {@code saveTimeout} and, once it
     * elapses, abandons the attempt <em>without cancelling the request already in flight</em> and issues
     * the next watermark. By the time the newer {@code save(40)} is offered, the stale {@code save(30)}
     * has long left this process; which of the two the cluster applies last is not something any local
     * check can order. The condition has to live where the write is applied.
     *
     * <p><strong>Contract (GitLab #75):</strong> a rejected (stale) write is not a failure — the future
     * completes normally, because the durable cursor is already at or past that position and the caller
     * has nothing to retry. Every other outcome must fail the returned future; the caller
     * ({@code CursorWatermarkPersister}) counts it, holds the watermark and retries it, and can do none
     * of that on a future that completed normally. Run the backend's write through
     * {@link #completeCursorSave} to get that classification, synchronous throws included.
     *
     * <p>This does not put the cursor back on the data path: a failed cursor save must still not fail
     * the batch that triggered it, and it does not — {@code saveEventLogPositionAsync} is called only
     * by the persister, on its own thread, separately from {@code writeEventLogDataAsync}.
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
     * External document version for a monotonic conditional cursor write, or {@code null} when the
     * position id cannot serve as one and the write must stay unconditional.
     *
     * <p>Both backends compare an {@code external} version against the document's current {@code _version}
     * and reject anything not strictly greater with HTTP 409 — exactly the monotonic guard the cursor
     * needs, in a single request and with no read-modify-write round trip (which is what
     * {@code if_seq_no}/{@code if_primary_term} would have required, since the save path never reads the
     * cursor) and no scripting (which a {@code _update} with a painless comparison would have required,
     * and which hardened clusters may disable).
     *
     * <p>Position ids are a per-session counter seeded from the resumed cursor and incremented per item,
     * so they are strictly positive and monotone across restarts. {@code null} is returned for a
     * non-positive id — the backends reject version {@code <= 0} outright, and refusing to persist such a
     * cursor at all would be a worse failure than the rollback this guards against.
     *
     * <p><strong>When the document can be ahead of the ids.</strong> A cursor document written by an
     * earlier build carries an internal {@code _version} equal to the number of saves it received, and
     * the first external-versioned write must exceed it; a position id is at least the number of saves
     * that preceded it (ids advance by at least one per save), so the guard normally admits it straight
     * away. Where it does not, the lag closes on its own — a refused write does not bump {@code _version}
     * while ids keep advancing — and from the first accepted write onwards {@code _version} equals the
     * position id exactly, which bounds the same lag after a hand-written rewind to about one save.
     * A document that stays ahead for longer means either a rewind that reset the ids (an export
     * restarted from the beginning) or a pre-2.5 deployment whose exporters share the unqualified
     * {@code current_position} document — the latter already overwrites its own cursors and is fixed by
     * giving each exporter a {@code storageQualifier}. {@link #completeCursorSave} escalates a run of
     * refusals to WARN so neither stays silent; the operator procedures are in {@code docs/RUNBOOKS.md},
     * "Откат курсора Elasticsearch / OpenSearch".
     */
    protected static Long externalCursorVersion(CursorDoc doc) {
        return doc.id() > 0 ? doc.id() : null;
    }

    /**
     * Shared completion handling for the conditional cursor write both backends issue: a rejected stale
     * write is reported as success, anything else fails the returned future.
     *
     * <p>A single refusal is the expected outcome for a straggler and stays at DEBUG. A <em>run</em> of
     * them with no accepted write in between is a different animal: it means the document's version
     * stands above the ids this exporter is producing, so the cursor is not advancing at all and every
     * restart re-reads from the same place. That must not stay invisible, hence the escalation to WARN
     * every {@link #CURSOR_CONFLICT_WARN_EVERY} consecutive refusals. The counter is reset by any
     * accepted write. It is deliberately not {@code cursor.failures}: nothing failed, and that counter
     * drives "the cursor storage is down" alerting.
     *
     * <p><strong>Everything else is a failure (GitLab #75).</strong> An unreachable node, a 503, a
     * cursor index the flood-stage watermark has blocked for writes, a rejected mapping — before #75
     * all of them completed the future normally too, and the sole caller of
     * {@code saveEventLogPositionAsync} is {@code CursorWatermarkPersister}, whose entire failure
     * handling hangs off that future: {@code cursor.failures} could not move for either backend, the
     * watermark left {@code pending} instead of being held, and the run continued with a durable cursor
     * frozen at the last accepted write. ClickHouse has always failed the future here; this is the same
     * classification. The javadoc note that a failed cursor save must not fail the batch that triggered
     * it still holds and is not what this changes — the cursor write has its own call path, separate
     * from {@code writeEventLogDataAsync}, on both backends.
     *
     * <p>The failure is logged at DEBUG only: the persister logs it at WARN, rate-limited by its
     * {@code warnInterval}, and it is the one that knows whether the watermark is being retried. Two
     * unbounded WARNs per failed save is what a cursor storage outage would otherwise produce.
     *
     * @param save the backend's in-flight write
     * @param doc  the document that write carries, for the log line
     */
    protected final CompletableFuture<Void> completeCursorSave(CompletableFuture<?> save, CursorDoc doc) {
        return save.<CompletableFuture<Void>>handle((_, ex) -> {
            if (ex == null) {
                consecutiveCursorConflicts.set(0);
                return CompletableFuture.completedFuture(null);
            }
            Throwable cause = unwrapCompletion(ex);
            if (httpStatusOf(cause) == HTTP_CONFLICT) {
                // A straggler abandoned by the persister's saveTimeout: the durable cursor is already at
                // or past this position, so there is nothing to write and nothing to retry.
                long consecutive = consecutiveCursorConflicts.incrementAndGet();
                if (consecutive % CURSOR_CONFLICT_WARN_EVERY == 0) {
                    logger.warn("{} has refused {} cursor writes in a row, latest at id {}: the stored "
                                    + "cursor document is newer than the positions this exporter produces, "
                                    + "so the cursor is not advancing — see docs/RUNBOOKS.md, "
                                    + "'Откат курсора Elasticsearch / OpenSearch'",
                            getStorageDisplayName(), consecutive, doc.id());
                } else {
                    logger.debug("{} rejected a stale cursor write at id {} (durable cursor is newer)",
                            getStorageDisplayName(), doc.id());
                }
                return CompletableFuture.completedFuture(null);
            }
            logger.debug("Failed to save event log position at id {} to {}",
                    doc.id(), getStorageDisplayName(), cause);
            return CompletableFuture.failedFuture(createStorageException(
                    "Failed to save event log position to " + getStorageDisplayName(), cause));
        }).thenCompose(f -> f);
    }

    /**
     * Shared completion handling for the cursor read both backends issue: only a 404 is reported as
     * "no cursor", everything else fails the future.
     *
     * <p>The distinction is what keeps {@code EventLogExporter.resolveStartPosition} honest. It reads
     * {@code null} as "first run" and starts from the beginning of the journal; before GitLab #74 every
     * read failure — an unreachable node, a timeout, a 5xx — was mapped to {@code null} here, so a
     * backend that was merely down produced a full re-read instead of the documented fail-fast, and
     * with the conditional cursor write of #50 the restarted-from-one position ids then lost to the
     * stored document's version, leaving the cursor stuck for the rest of the run.
     *
     * <p>A 404 has to stay {@code null}: on a fresh deployment the cursor index does not exist until
     * the first save creates it, and both backends answer a GET against a missing index with 404 (a
     * missing <em>document</em> in an existing index comes back as {@code found=false}, not an error).
     * Failing there would make every first start of a new exporter an error.
     *
     * <p><strong>Which 404 (GitLab #76).</strong> The status alone is not enough: a 404 can also come
     * from in front of the cluster — a reverse proxy, an API gateway, a wrong path prefix or base URL —
     * and reading that as "no cursor" reproduces the #74 failure mode under a configuration error,
     * silently, as if it were a first run. The exemption therefore also requires the cluster's own
     * {@link #INDEX_NOT_FOUND_ERROR_TYPE}. Measured against Elasticsearch 9.x and OpenSearch (see
     * {@code ElasticSearchCursorProxy404Test} / {@code OpenSearchCursorProxy404Test} and the E2E
     * {@code shouldHandleNonExistentCursorGracefully} on both):
     *
     * <pre>
     * source of the 404          Elasticsearch client            OpenSearch client
     * missing index (cluster)    404 index_not_found_exception   404 index_not_found_exception
     * proxy, JSON body           404 http_status_404             404 string_error
     * proxy, non-JSON body       TransportException, no status   JsonParsingException, no status
     * </pre>
     *
     * <p>Both clients spell the cluster's type identically, and both synthesize a different one for a
     * 404 they could parse but that was not a cluster error — so the narrowing needs no per-backend
     * spelling. A 404 whose body is not JSON at all never reaches this test: it arrives as a transport
     * or parse failure with no status, which already fails.
     *
     * @param read the backend's in-flight read
     */
    protected final CompletableFuture<EventLogPosition> completeCursorRead(
            CompletableFuture<EventLogPosition> read) {
        return read.handle((position, ex) -> {
            if (ex == null) {
                return CompletableFuture.completedFuture(position);
            }
            Throwable cause = unwrapCompletion(ex);
            if (httpStatusOf(cause) == HTTP_NOT_FOUND
                    && INDEX_NOT_FOUND_ERROR_TYPE.equals(errorTypeOf(cause))) {
                logger.debug("No cursor index '{}' in {} yet: {}",
                        cursorIndex, getStorageDisplayName(), cause.getMessage());
                return CompletableFuture.<EventLogPosition>completedFuture(null);
            }
            return CompletableFuture.<EventLogPosition>failedFuture(createStorageException(
                    "Failed to read event log position from " + getStorageDisplayName(), cause));
        }).thenCompose(f -> f);
    }

    /**
     * HTTP status carried by a backend exception, or {@link #NO_HTTP_STATUS} when the throwable is not
     * one of the backend client's. The argument is already unwrapped from its {@code CompletionException}.
     *
     * <p>The default classifies nothing, which makes {@link #completeCursorSave} treat every failure as a
     * failure — the conservative reading for a backend that has not opted into recognising conflicts.
     */
    protected int httpStatusOf(Throwable cause) {
        return NO_HTTP_STATUS;
    }

    /**
     * Backend error type carried by an exception ({@code index_not_found_exception} and the like), or
     * {@code null} when the throwable carries none. The argument is already unwrapped from its
     * {@code CompletionException}.
     *
     * <p>The default classifies nothing, which makes {@link #completeCursorRead} fail even on a 404
     * rather than report "no cursor" — the conservative reading for a backend that has not opted into
     * recognising error types, since reporting "no cursor" by mistake costs a full re-read.
     */
    protected String errorTypeOf(Throwable cause) {
        return null;
    }

    /** Peels the one {@code CompletionException} layer {@code CompletableFuture} adds to a dependent stage. */
    private static Throwable unwrapCompletion(Throwable ex) {
        return ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
    }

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
                GroupingResult grouped = IndexGroupingUtils.group(entities, eventLogItemsIndex, separation);
                reportGroupingAnomalies(grouped);
                processBatches(grouped.batches(), 0, Attempt.FIRST).join();
                return null;
            });
            return CompletableFuture.completedFuture(null);
        } catch (CircuitBreakerOpenException e) {
            logger.warn("Circuit breaker rejected write of {} items: {}", entities.size(), e.getMessage());
            return CompletableFuture.failedFuture(e);
        } catch (CompletionException e) {
            return CompletableFuture.failedFuture(ExceptionUtils.unwrapCompletion(e));
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /**
     * Logs and counts elements the grouping had to degrade. Both are reported even when {@code metrics}
     * is null — it is null on the manager and CLI paths, so the log line is the primary signal and the
     * counter only reinforces it.
     */
    private void reportGroupingAnomalies(GroupingResult grouped) {
        if (grouped.nullDateTimes() > 0) {
            logger.warn("{} items had an unreadable timestamp and were routed to '{}-{}' in {}",
                    grouped.nullDateTimes(), eventLogItemsIndex, "unknown", getStorageDisplayName());
            if (metrics != null) {
                metrics.recordIndexFallback(destination, grouped.nullDateTimes());
            }
        }
        if (grouped.nullItems() > 0) {
            // Not counted: a dropped element is a loss, and folding it into the "fallback" meter would
            // misread against events.lost / events.discarded. Unreachable through the internal
            // pipeline (the queue rejects nulls, and callers pass List.copyOf) — only a third-party
            // EventLogWriter caller can produce it.
            logger.warn("{} null items were dropped from the batch written to {}",
                    grouped.nullItems(), getStorageDisplayName());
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
    public CircuitBreaker getCircuitBreaker() {
        return circuitBreaker;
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

    /**
     * Writes {@code data} from {@code index} on, retrying a batch the backend partly refused.
     *
     * <p>Each write attempt connects first if there is no connection (GitLab #122): a failed connection
     * attempt is a failed write attempt, retried after the same pause as a failed bulk request, so a storage
     * that is down from the start gets as many attempts before the batch goes to the spill buffer as one
     * that goes down mid-session.
     *
     * <p>A connection attempt that ended in an {@link Error} is not retried: the batch is not
     * spilled (ADR-0007, ADR-0010).
     */
    private CompletableFuture<Void> processBatches(List<IndexBatch> data, int index, Attempt attempt) {
        if (index >= data.size()) {
            return CompletableFuture.completedFuture(null);
        }

        return connectionManager.connectIfNeeded()
                .handle((_, connectFailure) -> connectFailure == null
                        ? sendBatch(data, index, attempt)
                        : connectFailed(data, index, attempt, ExceptionUtils.unwrapCompletion(connectFailure)))
                .thenCompose(f -> f);
    }

    private CompletableFuture<Void> sendBatch(List<IndexBatch> data, int index, Attempt attempt) {
        IndexBatch item = data.get(index);

        var connected = connectionManager.getClient();
        if (connected == null) {
            // Another caller reset the client since the connection attempt: a failed write attempt like any
            // other, with no client of its own to reset.
            return retryWrite(data, index, attempt, new IllegalStateException(CLIENT_NOT_CONNECTED_MSG), null);
        }

        return executeBulk(connected, item)
                .handle((response, ex) -> handleBulkResponse(response, ex, item, data, index, attempt, connected))
                .thenCompose(f -> f);
    }

    private CompletableFuture<Void> connectFailed(List<IndexBatch> data, int index, Attempt attempt,
                                                  Throwable failure) {
        if (failure instanceof Error || connectionManager.isClosed()) {
            return CompletableFuture.failedFuture(failure);
        }
        logger.warn("Write attempt {}/{} to {} could not connect: {}",
                attempt.number() + 1, maximumRetries + 1, getStorageDisplayName(), failure.getMessage());
        return retryWrite(data, index, attempt, failure, null);
    }

    private CompletableFuture<Void> handleBulkResponse(BulkResult response, Throwable ex, IndexBatch item,
                                                        List<IndexBatch> data, int index, Attempt attempt,
                                                        C connected) {
        if (ex != null) {
            logger.error("Failed to write items to {} (Attempt {}/{}) : {}",
                    item.indexName(), attempt.number() + 1, maximumRetries + 1, ex.getMessage());
            return retryWrite(data, index, attempt, ex, connected);
        }

        if (response.hasErrors()) {
            FailedExtraction extraction = extractFailedItems(response, item);
            int n = item.entities().size();

            if (attempt.number() == 0 && extraction.unattributed() > 0 && metrics != null) {
                // First response only. handleBulkResponse runs once per retry attempt, so counting on
                // every attempt would report the same events two or three times and make this counter
                // incomparable with events.exported. The first response is also the one that describes
                // the backend; later ones describe our own retries.
                metrics.recordBulkUnattributed(destination, extraction.unattributed());
            }

            // WARN for news only. A response whose every rejection was logged before — the next retry
            // attempt, a replay of a hopeless spill batch — repeats what the log already says.
            // Unattributed failures carry no event to remember, so they are always news.
            boolean news = extraction.newRejections() > 0 || extraction.unattributed() > 0;
            warnOrDebug(news, ITEMS_FAILED_LOG,
                    extraction.failedItems().size(), n, item.indexName(), extraction.unattributed());

            // A fully unattributed response means the backend said "errors" but told us nothing usable.
            // Retrying the whole batch blindly multiplies duplicates (up to maximumRetries + 1 writes
            // plus the replay copy) for no gain, so allow exactly one more attempt and then hand the
            // batch to spill/replay. When attribution IS present the failing set shrinks with every
            // attempt, so the full retry budget is worth spending.
            boolean blind = extraction.unattributed() >= n;
            int budget = blind ? 1 : maximumRetries;

            if (attempt.number() >= budget) {
                // Do NOT silently drop. Fail the write so the exporter's spill/retry layer
                // (FallbackEventLogWriter) can persist the items to disk for later replay,
                // and so the cursor watermark does not advance past unrecoverable data.
                errorOrDebug(attempt.reportedNew() || news, STILL_FAILING_LOG,
                        extraction.failedItems().size(), n, item.indexName(), attempt.number() + 1);
                return CompletableFuture.failedFuture(createStorageException(String.format(
                        "%d items failed to index to %s after %d attempt(s)",
                        extraction.failedItems().size(), item.indexName(), attempt.number() + 1)));
            }

            List<IndexBatch> retryData = new ArrayList<>(data);
            retryData.set(index, new IndexBatch(item.indexName(), extraction.failedItems()));
            long delay = StorageUtils.calculateBackoffDelay(attempt.number(), retryBaseDelayMs,
                    maxRetryTimeout, AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC);
            return connectionManager.pause(Duration.ofMillis(delay))
                    .thenCompose(_ -> processBatches(retryData, index, attempt.next(news)));
        }

        logger.debug("{} items were written to {}", item.entities().size(), item.indexName());
        return processBatches(data, index + 1, Attempt.FIRST);
    }

    /**
     * Logs a rejection the log has not seen yet at WARN and a repeat at DEBUG: a batch the backend keeps
     * refusing is written again on every retry attempt and, once spilled, on every replay (issue #112).
     */
    private void warnOrDebug(boolean news, String format, Object... arguments) {
        if (news) {
            logger.warn(format, arguments);
        } else {
            logger.debug(format, arguments);
        }
    }

    /** {@link #warnOrDebug} for the batch's final ERROR. */
    private void errorOrDebug(boolean news, String format, Object... arguments) {
        if (news) {
            logger.error(format, arguments);
        } else {
            logger.debug(format, arguments);
        }
    }

    /**
     * Where the write of one batch stands: how many attempts it has had and whether any of them logged
     * a rejection for the first time. When none did, the batch's final ERROR is a repeat too — a replay
     * of a hopeless spill batch says nothing the log has not said (issue #112).
     *
     * @param number      zero-based number of the attempt
     * @param reportedNew whether an earlier attempt at this batch logged a rejection for the first time
     */
    private record Attempt(int number, boolean reportedNew) {

        static final Attempt FIRST = new Attempt(0, false);

        Attempt next(boolean news) {
            return new Attempt(number + 1, reportedNew || news);
        }
    }

    /**
     * Outcome of matching a bulk response against the batch that produced it.
     *
     * @param failedItems  entities that must be retried or spilled
     * @param unattributed how many of them the response did not actually account for — the tail beyond
     *                     a truncated {@code items} array, or the whole batch when the response claims
     *                     errors it cannot point at. Drives the retry budget: a fully unattributed
     *                     response cannot be narrowed down by retrying.
     * @param newRejections how many of the attributed rejections were logged for the first time
     */
    private record FailedExtraction(List<EventLogItem> failedItems, int unattributed, int newRejections) {}

    /**
     * Maps a bulk response onto the request positionally — which is sound only while the response has
     * at least as many entries as the request.
     *
     * <p>Anything the response does not clearly mark as succeeded is treated as failed. The previous
     * implementation bounded the scan by {@code responseItems.size()} and returned an empty list when
     * the response was empty, truncated or carried no error objects; the caller then logged "all
     * succeeded" at DEBUG and advanced the cursor over data the backend had rejected.
     */
    private FailedExtraction extractFailedItems(BulkResult response, IndexBatch item) {
        List<EventLogItem> entities = item.entities();
        List<BulkItemResult> responseItems = response.items();
        int n = entities.size();
        int m = responseItems.size();

        if (m > n) {
            // Protocol violation: positional mapping is meaningless, so nothing can be trusted.
            logger.error("Bulk response for {} carried {} results for {} documents; "
                    + "treating the whole batch as failed", item.indexName(), m, n);
            return new FailedExtraction(List.copyOf(entities), n, 0);
        }

        List<EventLogItem> failedItems = new ArrayList<>();
        int unattributed = 0;
        int newRejections = 0;

        for (int i = 0; i < n; i++) {
            if (i >= m) {
                // Beyond the end of a truncated response: never confirmed, so never assume success.
                failedItems.add(entities.get(i));
                unattributed++;
                continue;
            }
            BulkItemResult responseItem = responseItems.get(i);
            if (responseItem == null) {
                failedItems.add(entities.get(i));
                unattributed++;
                continue;
            }
            if (responseItem.error()) {
                EventLogItem entity = entities.get(i);
                boolean news = loggedRejections.recordIfNew(entity, responseItem.id(), responseItem.errorReason());
                if (news) {
                    newRejections++;
                }
                warnOrDebug(news, INDEX_ERROR_LOG,
                        responseItem.id(), item.indexName(), responseItem.errorReason());
                failedItems.add(entity);
            }
        }

        if (failedItems.isEmpty()) {
            // hasErrors was true, yet every entry reported success. The response contradicts itself and
            // cannot be used to decide what was persisted — fail the whole batch rather than advance
            // the cursor on its word.
            logger.error("Bulk response for {} reported errors but attributed none of {} documents; "
                    + "treating the whole batch as failed", item.indexName(), n);
            return new FailedExtraction(List.copyOf(entities), n, 0);
        }

        return new FailedExtraction(failedItems, unattributed, newRejections);
    }

    /**
     * Retries a write attempt that failed outright: resets the client the bulk request used, waits out the
     * pause and makes the next attempt, which connects anew. This pause, like the one before re-sending
     * rejected documents, is {@link ConnectionManager#pause} (GitLab #123).
     *
     * <p>Only the client the request used is reset, and only if it is still the current one (GitLab #122):
     * another caller may have connected anew since, and closing that fresh client would fail its requests
     * for nothing.
     *
     * @param failedClient the client the bulk request used; {@code null} if the attempt had none
     */
    private CompletableFuture<Void> retryWrite(List<IndexBatch> data, int currentIndex, Attempt attempt,
                                               Throwable ex, @Nullable C failedClient) {
        Throwable cause = ExceptionUtils.unwrapCompletion(ex);
        if (cause instanceof Error) {
            // An Error is not retried and not wrapped in StorageException: the decorator must not spill it
            // and the exporter fails the session so the next session re-reads the batch (ADR-0007, ADR-0013, #129).
            return CompletableFuture.failedFuture(cause);
        }
        if (attempt.number() >= maximumRetries) {
            return CompletableFuture.failedFuture(
                    createStorageException("Max retries reached for write operation", ex));
        }

        long delay = StorageUtils.calculateBackoffDelay(attempt.number(), retryBaseDelayMs,
                maxRetryTimeout, AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC);
        // Off the client's own I/O threads, which complete the failed request: closing the client from
        // one of them would wait for itself.
        CompletableFuture<Void> reset = failedClient != null
                ? CompletableFuture.runAsync(() -> connectionManager.resetClient(failedClient), executor)
                : CompletableFuture.completedFuture(null);
        return reset
                .thenCompose(_ -> connectionManager.pause(Duration.ofMillis(delay)))
                .thenCompose(_ -> processBatches(data, currentIndex, attempt.next(false)));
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
            return fixIndexName(customCursorIndex.toLowerCase(Locale.ROOT));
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
