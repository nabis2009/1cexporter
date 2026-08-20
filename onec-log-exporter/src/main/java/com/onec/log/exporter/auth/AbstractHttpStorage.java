package com.onec.log.exporter.auth;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerAware;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.connection.ConnectionManager;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.exporter.util.StorageUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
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
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import com.onec.log.core.exception.StorageException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Abstract base class for HTTP-based storage backends.
 *
 * <p>Consolidates the common infrastructure shared by all HTTP storage implementations:
 * connection lifecycle, circuit breaker, retry with exponential backoff, cursor persistence,
 * round-robin node selection with health checks, and graceful shutdown.
 *
 * <p>Subclasses must implement the abstract template methods to provide backend-specific
 * behavior: storage type name, health check path, success status code criteria,
 * payload sending logic, HTTP client creation, and exception factories.
 *
 * <h2>At-Least-Once Delivery Semantics</h2>
 *
 * <p>All implementations based on this class provide <strong>at-least-once</strong> delivery.
 * There is no transactional guarantee between the HTTP POST and cursor save: if the process
 * crashes after a successful POST but before the cursor is flushed to disk, the same batch will
 * be re-sent on restart.
 *
 * <p>The cursor uses a write-behind strategy: positions are buffered in memory and
 * flushed to disk periodically (configurable via {@link CursorConfig#flushIntervalSeconds()}).
 * An explicit flush is performed after each successful write to minimize the duplication window.
 *
 * @param <N> the node configuration type (e.g., LogstashNode, LokiNode)
 * @param <C> the connection type holding HttpClient and active node
 */
public abstract class AbstractHttpStorage<N extends AbstractStorageNode, C>
        implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter, CircuitBreakerAware {

    protected static final Duration DEFAULT_BATCH_TIMEOUT = Duration.ofSeconds(60);

    protected static final int MIN_CONNECTION_ATTEMPTS = 10;
    protected static final int NODE_RETRY_MULTIPLIER = 3;

    protected static final int HTTP_OK = 200;
    protected static final int HTTP_REQUEST_TIMEOUT = 408;
    protected static final int HTTP_TOO_MANY_REQUESTS = 429;
    protected static final int HTTP_SERVICE_UNAVAILABLE = 503;

    protected final Logger logger;
    protected final int maximumRetries;
    protected final Duration batchTimeout;
    protected final ExecutorService executor;
    protected final ExportMetrics metrics;
    protected final ConnectionManager<C> connectionManager;

    private final List<N> nodes;
    private final Duration maxRetryTimeout;
    private final long retryBaseDelayMs;
    private final AtomicInteger currentNodeIndex = new AtomicInteger(0);
    private final LogstashCursorStorage cursorStorage;
    private final CircuitBreaker circuitBreaker;
    /** Guards {@link #close()} against concurrent entry — see the javadoc there. */
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * Cursor file configuration for production use.
     *
     * @param filePath              the path for cursor file storage; must not be null
     * @param retryAttempts         number of cursor save retry attempts
     * @param retryDelayMs          delay between cursor save retries in milliseconds
     * @param flushIntervalSeconds  interval for periodic cursor flush to disk; must be at least 1
     */
    public record CursorConfig(Path filePath, int retryAttempts, long retryDelayMs, int flushIntervalSeconds) {
        public CursorConfig(Path filePath, int retryAttempts, long retryDelayMs) {
            this(filePath, retryAttempts, retryDelayMs, LogstashCursorStorage.DEFAULT_FLUSH_INTERVAL_SECONDS);
        }

        public CursorConfig {
            Objects.requireNonNull(filePath, "filePath must not be null");
            if (flushIntervalSeconds < 1) {
                throw new IllegalArgumentException("flushIntervalSeconds must be >= 1");
            }
        }
    }

    /**
     * Pre-connected client parameters for testing.
     *
     * @param cursorStorage  the cursor storage; must not be null
     * @param httpClient     pre-connected HTTP client; may be null
     * @param activeNode     active node; may be null
     */
    public record TestConnectionParams<N>(
            LogstashCursorStorage cursorStorage,
            HttpClient httpClient,
            N activeNode) {
        public TestConnectionParams {
            Objects.requireNonNull(cursorStorage, "cursorStorage must not be null");
        }
    }

    /**
     * Production constructor: creates executor, cursor storage, circuit breaker,
     * and connection manager from settings and cursor configuration.
     *
     * @param settings       the storage configuration; must not be null
     * @param nodes          the list of nodes; must not be empty
     * @param cursorConfig   the cursor file configuration; must not be null
     * @param logger         the logger to use; if null, a default logger for the subclass is created
     * @param metrics        the metrics collector; may be null
     * @param batchTimeout   timeout for batch write operations; if null, defaults to 60s
     */
    protected AbstractHttpStorage(AbstractStorageSettings settings,
                                  List<N> nodes,
                                  CursorConfig cursorConfig,
                                  Logger logger,
                                  ExportMetrics metrics,
                                  Duration batchTimeout) {
        Objects.requireNonNull(settings, "settings must not be null");
        Objects.requireNonNull(cursorConfig, "cursorConfig must not be null");

        this.logger = logger != null ? logger : LoggerFactory.getLogger(getClass());
        this.nodes = List.copyOf(nodes);
        this.maximumRetries = settings.getMaximumRetries();
        this.maxRetryTimeout = settings.getMaxRetryTimeout();
        this.retryBaseDelayMs = settings.getRetryBaseDelayMs();
        this.batchTimeout = batchTimeout != null ? batchTimeout : DEFAULT_BATCH_TIMEOUT;
        this.metrics = metrics;

        checkSettings();

        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.cursorStorage = new LogstashCursorStorage(cursorConfig.filePath(), this.logger, null,
                cursorConfig.retryAttempts(), cursorConfig.retryDelayMs(),
                cursorConfig.flushIntervalSeconds());
        this.circuitBreaker = buildCircuitBreaker(settings);
        this.connectionManager = buildConnectionManager(null);
    }

    /**
     * Test constructor: accepts pre-built cursor storage and optional pre-connected client.
     *
     * @param settings       the storage configuration; must not be null
     * @param nodes          the list of nodes
     * @param testParams     the test connection parameters; must not be null
     * @param logger         the logger to use; if null, a default logger for the subclass is created
     * @param metrics        the metrics collector; may be null
     * @param batchTimeout   timeout for batch write operations; if null, defaults to 60s
     */
    protected AbstractHttpStorage(AbstractStorageSettings settings,
                                  List<N> nodes,
                                  TestConnectionParams<N> testParams,
                                  Logger logger,
                                  ExportMetrics metrics,
                                  Duration batchTimeout) {
        Objects.requireNonNull(settings, "settings must not be null");
        Objects.requireNonNull(testParams, "testParams must not be null");

        this.logger = logger != null ? logger : LoggerFactory.getLogger(getClass());
        this.nodes = List.copyOf(nodes);
        this.maximumRetries = settings.getMaximumRetries();
        this.maxRetryTimeout = settings.getMaxRetryTimeout();
        this.retryBaseDelayMs = settings.getRetryBaseDelayMs();
        this.batchTimeout = batchTimeout != null ? batchTimeout : DEFAULT_BATCH_TIMEOUT;
        this.metrics = metrics;

        checkSettings();

        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.cursorStorage = testParams.cursorStorage();
        this.circuitBreaker = buildCircuitBreaker(settings);
        C preConnected = (testParams.httpClient() != null && testParams.activeNode() != null)
                ? createConnection(testParams.httpClient(), testParams.activeNode()) : null;
        this.connectionManager = buildConnectionManager(preConnected);
    }

    // === Abstract template methods ===

    /**
     * Returns the storage type identifier used in logging and metrics.
     */
    protected abstract String getStorageType();

    /**
     * Returns the health check endpoint path (appended to the node host URL).
     * Return an empty string if the root URL should be used.
     */
    protected abstract String getHealthCheckPath();

    /**
     * Determines whether the given HTTP status code indicates a successful response.
     */
    protected abstract boolean isSuccessfulStatusCode(int statusCode);

    /**
     * Sends the given entities to the backend. Called after connection is established
     * and circuit breaker check has passed. Subclasses implement backend-specific
     * payload building and HTTP request logic.
     *
     * @param entities the events to send; never null or empty
     * @param attempt  the current attempt number (0-based)
     * @return a future that completes when the send operation finishes
     */
    protected abstract CompletableFuture<Void> doSendAsync(List<EventLogItem> entities, int attempt);

    /**
     * Creates an HttpClient configured for the given node (SSL, timeouts, etc.).
     * Subclasses may keep a package-private {@code createHttpClient} method
     * and delegate from this hook, allowing test subclasses in the same package
     * to override the package-private method without changing visibility.
     */
    protected abstract HttpClient newHttpClientForNode(N node);

    /**
     * Creates a connection object wrapping the HttpClient and the active node.
     */
    protected abstract C createConnection(HttpClient client, N node);

    /**
     * Extracts the HttpClient from a connection object.
     */
    protected abstract HttpClient getHttpClient(C connection);

    /**
     * Returns the connect timeout for the given node.
     */
    protected abstract Duration getConnectTimeout(N node);

    /**
     * Creates a backend-specific storage exception with the given message.
     */
    protected abstract RuntimeException createStorageException(String message);

    /**
     * Creates a backend-specific storage exception with the given message and cause.
     */
    protected abstract RuntimeException createStorageException(String message, Throwable cause);

    // === Final implementations of EventLogWriter / EventLogPositionReader ===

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
            return CompletableFuture.failedFuture(
                    createStorageException("Storage is closed"));
        }

        try {
            circuitBreaker.execute(() -> {
                connectionManager.connectIfNeeded()
                        .thenCompose(_ -> doSendAsync(entities, 0))
                        .join();
                return null;
            }, AbstractHttpStorage::countsAsBackendFailure);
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

    /**
     * A non-retryable client error: HTTP 4xx other than 429 (rate limited, retried with backoff)
     * and 408 (request timeout, transient). The request is bad, not the backend — the batch is
     * failed fast (no retry, no reconnect) but is still eligible for the disk spill buffer, and it
     * must not trip the circuit breaker (see {@link #countsAsBackendFailure}).
     */
    protected static boolean isNonRetryableClientError(int statusCode) {
        return statusCode >= 400 && statusCode < 500
                && statusCode != HTTP_TOO_MANY_REQUESTS
                && statusCode != HTTP_REQUEST_TIMEOUT;
    }

    /**
     * Circuit-breaker failure predicate: a non-retryable {@link StorageException} (a 4xx client
     * error) reflects a bad request, not backend health, so it does not count. Everything else
     * (5xx, connection errors, timeouts) does. The cause is unwrapped from the
     * CompletionException/ExecutionException that {@code .join()} adds.
     */
    private static boolean countsAsBackendFailure(Throwable thrown) {
        Throwable cause = ExceptionUtils.unwrapCompletion(thrown);
        return !(cause instanceof StorageException storage && !storage.isRetryable());
    }

    @Override
    public final CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        return cursorStorage.readPositionAsync();
    }

    @Override
    public final CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
        if (position == null) {
            return CompletableFuture.completedFuture(null);
        }
        // Cursor persistence is driven by the exporter's gap-free watermark, decoupled from the
        // HTTP send. Persist and force a flush so the durable cursor never advances past data
        // that has not been handled.
        return cursorStorage.savePositionAsync(position).thenRun(cursorStorage::flush);
    }

    /**
     * Closes the storage. Idempotent: repeat calls return immediately.
     *
     * <p>The guard exists for concurrent, not sequential, calls. {@code EventLogExporter}
     * closes the writer on a separate thread with a time budget and hands control back
     * once that budget expires, so a second closer can enter while the first is still
     * inside. Without the guard two threads would race in {@code CircuitBreaker.close()},
     * which iterates a plain list and then clears it, and the second would block in
     * {@code executor.close()} until in-flight sends finish.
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
                try {
                    cursorStorage.close();
                } finally {
                    circuitBreaker.close();
                }
            }
        }
    }

    // === Protected helper methods for subclass use ===

    /**
     * Optional retry helper for subclasses that delegate retry to the superclass.
     *
     * <p>Retries the send operation with exponential backoff, optionally triggering
     * reconnection before the next attempt. When the retries are exhausted the returned future
     * fails and the caller decides the outcome — this class never accounts the batch itself
     * (see the ownership contract on {@code EventLogExporter.WriteOutcome}): the exception is
     * retriable, so {@code FallbackEventLogWriter} spills the batch and the replay delivers it.
     *
     * <p>Subclasses that implement per-batch retry logic (e.g., {@code LogstashStorage}
     * which splits entities into index batches and retries each batch independently)
     * may manage retries entirely within {@link #doSendAsync} without calling this method.
     *
     * @param entities  the events to retry
     * @param attempt   the current attempt number (0-based)
     * @param ex        the exception that triggered the retry
     * @param reconnect whether to reconnect before retrying
     * @return a future that completes when retry finishes (or fails)
     */
    protected CompletableFuture<Void> retryWithStrategy(List<EventLogItem> entities, int attempt,
                                                        Throwable ex, boolean reconnect) {
        return retryWithStrategy(entities, attempt, ex, reconnect, null);
    }

    /**
     * Retry helper that additionally honors a server-requested {@code Retry-After} (task 8.3.2): the
     * effective delay is {@code max(exponentialBackoff, retryAfter)}, capped at the configured
     * max-retry-timeout so a hostile/huge value cannot stall the pipeline indefinitely. Sustained
     * throttling still trips the circuit breaker, which provides pipeline-level backpressure (the
     * exporter then spills/pauses) — so no separate exporter-side throttle is needed (avoids double-throttle).
     *
     * @param retryAfter server-requested minimum delay (from the {@code Retry-After} header); may be null
     */
    protected CompletableFuture<Void> retryWithStrategy(List<EventLogItem> entities, int attempt,
                                                        Throwable ex, boolean reconnect,
                                                        @Nullable Duration retryAfter) {
        if (attempt >= maximumRetries) {
            // Not accounted here on purpose: the failure is retriable, so the batch may still be
            // spilled and replayed. Only the exporter knows the final outcome.
            logger.error("{} items undelivered after {} retry attempts to {}",
                    entities.size(), maximumRetries, getStorageType());
            return CompletableFuture.failedFuture(
                    createStorageException("Failed to send payload after " + maximumRetries + " retries", ex));
        }

        long delay = effectiveRetryDelay(attempt, retryAfter);
        CompletableFuture<Void> chain = reconnect
                ? CompletableFuture.runAsync(connectionManager::reconnectOnFailure, executor)
                : CompletableFuture.completedFuture(null);
        return chain
                .thenCompose(_ -> StorageUtils.delayedFuture(delay, executor))
                .thenCompose(_ -> doSendAsync(entities, attempt + 1));
    }

    /**
     * Calculates the exponential backoff delay for the given attempt.
     */
    protected long calculateBackoffDelay(int attempt) {
        return StorageUtils.calculateBackoffDelay(attempt, retryBaseDelayMs, maxRetryTimeout, AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC);
    }

    /** Effective retry delay: exponential backoff raised to a server {@code Retry-After} floor, capped. */
    private long effectiveRetryDelay(int attempt, @Nullable Duration retryAfter) {
        long backoff = calculateBackoffDelay(attempt);
        if (retryAfter == null || retryAfter.isNegative()) {
            return backoff;
        }
        long cap = maxRetryTimeout != null
                ? maxRetryTimeout.toMillis()
                : AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC * 1000L;
        long floor = Math.min(retryAfter.toMillis(), cap);
        return Math.max(backoff, floor);
    }

    /**
     * Extracts and parses the {@code Retry-After} header from a response, if present (task 8.3.2).
     *
     * @return the requested delay, or empty when absent/unparseable
     */
    protected static Optional<Duration> retryAfter(HttpResponse<?> response) {
        if (response == null || response.headers() == null) {
            return Optional.empty();
        }
        return response.headers().firstValue("Retry-After").flatMap(StorageUtils::parseRetryAfter);
    }

    // === Connection management ===

    private C connectToAnyNode() {
        int attempts = 0;
        int maxAttempts = Math.max(MIN_CONNECTION_ATTEMPTS, nodes.size() * NODE_RETRY_MULTIPLIER);

        while (attempts < maxAttempts) {
            if (Thread.currentThread().isInterrupted()) {
                throw createStorageException("Connection interrupted");
            }

            C connection = tryConnectToNextNode();
            if (connection != null) {
                return connection;
            }

            attempts++;
            if (attempts < maxAttempts) {
                sleepWithBackoff(attempts - 1);
            }
        }

        throw createStorageException(
                "Failed to connect to any of " + nodes.size() + " " + getStorageType() + " nodes.");
    }

    private C tryConnectToNextNode() {
        int nodeIndex = (currentNodeIndex.getAndIncrement() & 0x7FFFFFFF) % nodes.size();
        N candidateNode = nodes.get(nodeIndex);
        String hostUrl = candidateNode.getHost();
        String healthCheckPath = getHealthCheckPath();

        logger.info("Trying to connect to {} at {}", getStorageType(), hostUrl);

        HttpClient client = null;
        try {
            client = newHttpClientForNode(candidateNode);

            String healthCheckUrl = hostUrl + healthCheckPath;
            HttpRequest healthCheck = HttpRequest.newBuilder()
                    .uri(URI.create(healthCheckUrl))
                    .timeout(getConnectTimeout(candidateNode))
                    .GET()
                    .build();

            HttpResponse<String> response = client.send(healthCheck, HttpResponse.BodyHandlers.ofString());

            if (isSuccessfulStatusCode(response.statusCode())) {
                logger.info("Successfully connected to {} at {}", getStorageType(), hostUrl);
                return createConnection(client, candidateNode);
            }

            logger.warn("Health check failed for {}: HTTP {}", hostUrl, response.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("Connection to {} interrupted", hostUrl);
        } catch (Exception e) {
            logger.warn("Failed to connect to {}: {}", hostUrl, e.getMessage());
        }

        if (client != null) {
            try {
                client.close();
            } catch (Exception e) {
                logger.debug("Failed to close HttpClient: {}", e.getMessage());
            }
        }

        return null;
    }

    private void sleepWithBackoff(int attempt) {
        long delay = calculateBackoffDelay(attempt);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private CircuitBreaker buildCircuitBreaker(AbstractStorageSettings settings) {
        return CircuitBreaker.builder(getStorageType() + "-storage")
                .failureThreshold(settings.getCircuitBreakerFailureThreshold())
                .waitDurationInOpenState(Duration.ofSeconds(settings.getCircuitBreakerWaitDurationSec()))
                .permittedCallsInHalfOpen(settings.getCircuitBreakerPermittedCallsInHalfOpen())
                .meterRegistry(ExportMetrics.registryOf(metrics))
                .build();
    }

    private ConnectionManager<C> buildConnectionManager(C preConnected) {
        var builder = ConnectionManager.<C>builder(getStorageType() + "-storage")
                .connectFactory(this::connectToAnyNode)
                .closeAction(conn -> getHttpClient(conn).close())
                .closedExceptionSupplier(() -> createStorageException("Storage is closed"))
                .propagateMdc(true);
        if (preConnected != null) {
            builder.preConnectedClient(preConnected);
        }
        return builder.build();
    }

    private void checkSettings() {
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException(getStorageType() + " nodes are not specified");
        }
        for (N node : nodes) {
            if (node.getHost() == null || node.getHost().isBlank()) {
                throw new IllegalArgumentException(getStorageType() + " node host is not specified");
            }
        }
    }

    // === Accessors ===

    /**
     * Returns the current state of the circuit breaker.
     *
     * @return the circuit breaker state
     */
    @Override
    public CircuitBreaker.State getCircuitBreakerState() {
        return circuitBreaker.getState();
    }

    /**
     * Returns the cursor storage used by this storage.
     *
     * @return the cursor storage
     */
    public LogstashCursorStorage getCursorStorage() {
        return cursorStorage;
    }
}
