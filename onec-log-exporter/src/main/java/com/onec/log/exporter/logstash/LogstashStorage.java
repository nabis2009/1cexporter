package com.onec.log.exporter.logstash;

import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.core.util.SslUtils;
import com.onec.log.exporter.auth.AbstractStorageSettings;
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

import javax.net.ssl.SSLContext;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Logstash TCP Input storage implementation for event log export.
 *
 * <p>Implements {@link EventLogWriter} and {@link EventLogPositionReader} using
 * persistent TCP connections with JSON Lines protocol for fire-and-forget event delivery.
 *
 * <p>Features:
 * <ul>
 *   <li>TCP JSON Lines protocol (fire-and-forget, no ACK)</li>
 *   <li>CircuitBreaker for fault tolerance</li>
 *   <li>Exponential backoff retry</li>
 *   <li>Virtual threads for async I/O</li>
 *   <li>Round-robin node selection</li>
 *   <li>SSL/TLS support with custom truststores</li>
 *   <li>File-based cursor storage via {@link LogstashCursorStorage}</li>
 *   <li>Index metadata via {@code @metadata.index} field</li>
 * </ul>
 *
 * <h2>At-Least-Once Delivery Semantics</h2>
 *
 * <p>This implementation provides <strong>at-least-once</strong> delivery. Events are sent
 * over TCP as JSON Lines. If the process crashes before the cursor position is persisted,
 * the same batch will be re-sent on restart.
 *
 * <h2>Outcome Accounting</h2>
 *
 * <p>This storage <strong>never</strong> accounts the outcome of a batch: it either returns
 * normally or fails the future, and the caller decides what happened. Recording a loss here
 * would be wrong twice over — the exception thrown on retry exhaustion is retriable, so
 * {@code FallbackEventLogWriter} spills the batch to disk and the replay delivers it (no loss
 * at all), and the exporter counts the same batch again once its own retry layer gives up.
 * The sole owners of {@code events.lost} are {@code EventLogExporter} and
 * {@code FallbackEventLogWriter}; see the {@code WriteOutcome} javadoc.
 *
 * <p>One consequence of that ownership: {@code sendAllBatches} splits a batch by target index
 * and sends the parts sequentially, so a failure on the third part leaves the first two already
 * delivered — yet the exporter spills and re-delivers the whole batch. Duplicates are expected
 * under the at-least-once contract above.
 *
 * <p>Example Logstash pipeline configuration:
 * <pre>
 * input {
 *   tcp {
 *     port =&gt; 5044
 *     codec =&gt; json_lines
 *   }
 * }
 * </pre>
 */
public class LogstashStorage implements EventLogWriter, EventLogPositionReader,
        EventLogPositionWriter, CircuitBreakerAware {

    private static final String STORAGE_TYPE = "logstash";
    private static final int MIN_CONNECTION_ATTEMPTS = 10;
    private static final int NODE_RETRY_MULTIPLIER = 3;
    private static final int DEFAULT_SOCKET_BUFFER_SIZE = 65536;

    private static final byte[] METADATA_PREFIX = "{\"@metadata\":{\"index\":\"".getBytes(StandardCharsets.UTF_8);
    private static final byte[] METADATA_SUFFIX = "\"},".getBytes(StandardCharsets.UTF_8);
    private static final byte NEWLINE = '\n';

    private static final JsonMapper MAPPER = ObjectMapperFactory.createDefault();

    private static final Logger LOG = LoggerFactory.getLogger(LogstashStorage.class);

    record LogstashConnection(Socket socket, OutputStream outputStream,
                              LogstashNode node) implements AutoCloseable {
        @Override
        public void close() {
            try {
                outputStream.flush();
            } catch (IOException e) {
                LOG.debug("Failed to flush output stream on close: {}", e.getMessage());
            }
            try {
                socket.close();
            } catch (IOException e) {
                LOG.debug("Failed to close socket: {}", e.getMessage());
            }
        }
    }

    private final Logger logger;
    private final List<LogstashNode> nodes;
    private final String index;
    private final String separation;
    private final int maximumRetries;
    private final Duration maxRetryTimeout;
    private final long retryBaseDelayMs;
    private final int socketBufferSize;
    private final boolean keepAliveEnabled;
    private final ExportMetrics metrics;
    private final ConnectionManager<LogstashConnection> connectionManager;
    private final LogstashCursorStorage cursorStorage;
    private final CircuitBreaker circuitBreaker;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicInteger currentNodeIndex = new AtomicInteger(0);
    private final AtomicLong reconnectGeneration = new AtomicLong(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * Creates a LogstashStorage with the given settings.
     *
     * @param settings the storage configuration; must not be null
     * @param cursorFilePath the path for cursor file storage; must not be null
     */
    public LogstashStorage(LogstashStorageSettings settings, Path cursorFilePath) {
        this(settings, cursorFilePath, null, null);
    }

    /**
     * Creates a LogstashStorage with the given settings and logger.
     *
     * @param settings the storage configuration; must not be null
     * @param cursorFilePath the path for cursor file storage; must not be null
     * @param logger the logger to use; if null, a default logger is created
     */
    public LogstashStorage(LogstashStorageSettings settings, Path cursorFilePath, Logger logger) {
        this(settings, cursorFilePath, logger, null);
    }

    /**
     * Creates a LogstashStorage with all configuration options.
     *
     * @param settings the storage configuration; must not be null
     * @param cursorFilePath the path for cursor file storage; must not be null
     * @param logger the logger to use; if null, a default logger is created
     * @param metrics the metrics collector; may be null
     */
    public LogstashStorage(LogstashStorageSettings settings, Path cursorFilePath,
                           Logger logger, ExportMetrics metrics) {
        this(settings,
                Objects.requireNonNull(cursorFilePath, "cursorFilePath must not be null"),
                logger, metrics, null, null);
    }

    /**
     * Test constructor for mocking dependencies.
     */
    protected LogstashStorage(LogstashStorageSettings settings,
                              LogstashCursorStorage cursorStorage,
                              Logger logger,
                              ExportMetrics metrics,
                              LogstashConnection preConnected) {
        this(settings, null, logger, metrics,
                Objects.requireNonNull(cursorStorage, "cursorStorage must not be null"),
                preConnected);
    }

    private LogstashStorage(LogstashStorageSettings settings, Path cursorFilePath,
                            Logger logger, ExportMetrics metrics,
                            LogstashCursorStorage cursorStorage,
                            LogstashConnection preConnected) {
        Objects.requireNonNull(settings, "settings must not be null");

        this.logger = logger != null ? logger : LoggerFactory.getLogger(LogstashStorage.class);
        this.nodes = List.copyOf(settings.getNodes());
        this.index = settings.getIndex();
        this.separation = settings.getSeparation();
        this.maximumRetries = settings.getMaximumRetries();
        this.maxRetryTimeout = settings.getMaxRetryTimeout();
        this.retryBaseDelayMs = settings.getRetryBaseDelayMs();
        this.socketBufferSize = settings.getSocketBufferSize() > 0
                ? settings.getSocketBufferSize() : DEFAULT_SOCKET_BUFFER_SIZE;
        this.keepAliveEnabled = settings.isKeepAliveEnabled();
        this.metrics = metrics;

        checkSettings();

        this.cursorStorage = cursorStorage != null ? cursorStorage
                : new LogstashCursorStorage(cursorFilePath, this.logger, null,
                settings.getCursorRetryAttempts(), settings.getCursorRetryDelayMs());
        this.circuitBreaker = buildCircuitBreaker(settings);
        this.connectionManager = buildConnectionManager(preConnected);
    }

    /**
     * Writes event log data synchronously within the circuit breaker, returning
     * an already-completed future. The blocking semantics are intentional: TCP
     * fire-and-forget does not support per-request async responses, and the
     * circuit breaker requires synchronous execution to track failures accurately.
     */
    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
        if (entities == null || entities.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        if (connectionManager.isClosed()) {
            return CompletableFuture.failedFuture(
                    new LogstashStorageException("Storage is closed"));
        }

        try {
            circuitBreaker.execute(() -> {
                connectionManager.connectIfNeeded().join();
                sendAllBatches(entities);
                return null;
            });
            return CompletableFuture.completedFuture(null);
        } catch (CircuitBreakerOpenException e) {
            logger.warn("Circuit breaker is open, rejecting write of {} items", entities.size());
            return CompletableFuture.failedFuture(e);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override
    public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        return cursorStorage.readPositionAsync();
    }

    @Override
    public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
        if (position == null) {
            return CompletableFuture.completedFuture(null);
        }
        // Driven by the exporter's gap-free watermark, decoupled from the data send.
        return cursorStorage.savePositionAsync(position).thenRun(cursorStorage::flush);
    }

    @Override
    public CircuitBreaker.State getCircuitBreakerState() {
        return circuitBreaker.getState();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            connectionManager.close();
        } finally {
            try {
                cursorStorage.close();
            } finally {
                circuitBreaker.close();
            }
        }
    }

    /**
     * Returns the cursor storage used by this storage.
     *
     * @return the cursor storage
     */
    public LogstashCursorStorage getCursorStorage() {
        return cursorStorage;
    }

    private void sendAllBatches(List<EventLogItem> entities) {
        String baseIndex = (index != null && !index.isBlank()) ? index : "eventlog";
        List<IndexBatch> indexBatches = IndexGroupingUtils.groupByDateTimeSeparation(
                entities, baseIndex, separation);

        for (IndexBatch batch : indexBatches) {
            sendBatchWithRetry(batch, 0);
        }
    }

    private void sendBatchWithRetry(IndexBatch batch, int attempt) {
        try {
            sendBatch(batch);
            logger.debug("{} items sent to {}", batch.entities().size(), batch.indexName());
        } catch (Exception e) {
            boolean lastAttempt = attempt >= maximumRetries;
            logSendFailure(batch, attempt, e, lastAttempt);

            if (lastAttempt) {
                // Not accounted here on purpose: the batch may still be delivered. The thrown
                // exception is retriable, so FallbackEventLogWriter spills it to disk and the
                // replay delivers it later. Only the exporter knows the final outcome — see the
                // ownership contract in the class javadoc.
                logger.error("{} items undelivered after {} retry attempts to {}",
                        batch.entities().size(), maximumRetries, batch.indexName());
                throw new LogstashStorageException(
                        "Failed to send batch after " + maximumRetries + " retries", e);
            }

            reconnectAndBackoff(attempt);
            sendBatchWithRetry(batch, attempt + 1);
        }
    }

    private void logSendFailure(IndexBatch batch, int attempt, Exception e, boolean lastAttempt) {
        if (lastAttempt) {
            logger.error("Failed to send batch to {} (final attempt {}/{}): {}",
                    batch.indexName(), attempt + 1, maximumRetries + 1, e.getMessage());
        } else {
            logger.warn("Failed to send batch to {} (attempt {}/{}, will retry): {}",
                    batch.indexName(), attempt + 1, maximumRetries + 1, e.getMessage());
        }
    }

    /** Bumps the reconnect generation (once per failure round) and sleeps out the backoff delay. */
    private void reconnectAndBackoff(int attempt) {
        long currentGen = reconnectGeneration.get();
        if (reconnectGeneration.compareAndSet(currentGen, currentGen + 1)) {
            try {
                connectionManager.reconnectOnFailure();
            } catch (Exception reconnectEx) {
                logger.warn("Reconnect attempt failed: {}", reconnectEx.getMessage());
            }
        }

        long delay = calculateBackoffDelay(attempt);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new LogstashStorageException("Interrupted during retry backoff", ie);
        }
    }

    private void sendBatch(IndexBatch batch) {
        byte[] payload = serializeBatch(batch);

        writeLock.lock();
        try {
            // Holding writeLock ensures atomicity of get-client + write —
            // no other writer can interleave between socket reference and use.
            LogstashConnection connection = connectionManager.getClient();
            if (connection == null) {
                throw new LogstashStorageException("TCP connection is not established");
            }
            OutputStream out = connection.outputStream();
            out.write(payload);
            out.flush();
        } catch (IOException e) {
            throw new LogstashStorageException("Failed to send TCP batch", e);
        } finally {
            writeLock.unlock();
        }
    }

    private byte[] serializeBatch(IndexBatch batch) {
        byte[] indexNameBytes = batch.indexName().getBytes(StandardCharsets.UTF_8);
        var buf = new ByteArrayOutputStream(batch.entities().size() * 512);
        try {
            for (EventLogItem item : batch.entities()) {
                buf.write(serializeEvent(item, indexNameBytes));
                buf.write(NEWLINE);
            }
        } catch (IOException e) {
            throw new LogstashStorageException("Failed to serialize batch", e);
        }
        return buf.toByteArray();
    }

    byte[] serializeEvent(EventLogItem item, byte[] indexNameBytes) throws IOException {
        byte[] itemJson = MAPPER.writeValueAsBytes(item);
        if (itemJson.length == 0 || itemJson[0] != '{') {
            throw new LogstashStorageException(
                    "Unexpected JSON serialization: expected '{' at position 0, got: "
                            + (itemJson.length == 0 ? "<empty>" : String.valueOf((char) itemJson[0])));
        }
        var buf = new ByteArrayOutputStream(itemJson.length + indexNameBytes.length + 32);
        buf.write(METADATA_PREFIX);
        buf.write(indexNameBytes);
        buf.write(METADATA_SUFFIX);
        buf.write(itemJson, 1, itemJson.length - 1);
        return buf.toByteArray();
    }

    private LogstashConnection connectToAnyNode() {
        int attempts = 0;
        int maxAttempts = Math.max(MIN_CONNECTION_ATTEMPTS, nodes.size() * NODE_RETRY_MULTIPLIER);

        while (attempts < maxAttempts) {
            if (Thread.currentThread().isInterrupted()) {
                throw new LogstashStorageException("Connection interrupted");
            }

            LogstashConnection connection = tryConnectToNextNode();
            if (connection != null) {
                return connection;
            }

            attempts++;
            if (attempts < maxAttempts) {
                sleepWithBackoff(attempts - 1);
            }
        }

        throw new LogstashStorageException(
                "Failed to connect to any of " + nodes.size() + " logstash nodes.");
    }

    private LogstashConnection tryConnectToNextNode() {
        int nodeIndex = (currentNodeIndex.getAndIncrement() & 0x7FFFFFFF) % nodes.size();
        LogstashNode candidateNode = nodes.get(nodeIndex);
        String hostName = candidateNode.getHostName();
        int port = candidateNode.getPort();

        logger.info("Trying to connect to logstash (TCP) at {}:{}", hostName, port);

        Socket socket = null;
        try {
            socket = createSocket(candidateNode);
            socket.setSoTimeout((int) candidateNode.getSocketTimeout().toMillis());
            socket.setKeepAlive(keepAliveEnabled);
            socket.connect(
                    new InetSocketAddress(hostName, port),
                    (int) candidateNode.getConnectTimeout().toMillis());

            var out = new BufferedOutputStream(socket.getOutputStream(), socketBufferSize);

            logger.info("Successfully connected to logstash (TCP) at {}:{}", hostName, port);
            return new LogstashConnection(socket, out, candidateNode);
        } catch (IOException | GeneralSecurityException e) {
            logger.warn("Failed to connect to {}:{}: {}", hostName, port, e.getMessage());
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException _) {
                    logger.debug("Failed to close socket for {}:{}", hostName, port);
                }
            }
            return null;
        }
    }

    private Socket createSocket(LogstashNode node) throws IOException, GeneralSecurityException {
        boolean useSsl = requiresSsl(node);
        if (!useSsl) {
            return new Socket();
        }

        SSLContext sslContext;
        if (!node.isSslVerificationEnabled()) {
            sslContext = SslUtils.createInsecureSslContext();
        } else if (node.getTruststorePath() != null && !node.getTruststorePath().isBlank()) {
            Path truststorePath = Path.of(node.getTruststorePath());
            char[] password = node.getTruststorePassword() != null
                    ? node.getTruststorePassword().toCharArray() : null;
            sslContext = SslUtils.createSslContext(truststorePath, password);
        } else {
            sslContext = SSLContext.getDefault();
        }

        return sslContext.getSocketFactory().createSocket();
    }

    private static boolean requiresSsl(LogstashNode node) {
        String host = node.getHost();
        if (host != null && host.toLowerCase(java.util.Locale.ROOT).startsWith("ssl://")) {
            return true;
        }
        return node.getTruststorePath() != null && !node.getTruststorePath().isBlank();
    }

    private void sleepWithBackoff(int attempt) {
        long delay = calculateBackoffDelay(attempt);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private long calculateBackoffDelay(int attempt) {
        return StorageUtils.calculateBackoffDelay(attempt, retryBaseDelayMs, maxRetryTimeout,
                AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC);
    }

    private CircuitBreaker buildCircuitBreaker(LogstashStorageSettings settings) {
        return CircuitBreaker.builder(STORAGE_TYPE + "-storage")
                .failureThreshold(settings.getCircuitBreakerFailureThreshold())
                .waitDurationInOpenState(Duration.ofSeconds(settings.getCircuitBreakerWaitDurationSec()))
                .permittedCallsInHalfOpen(settings.getCircuitBreakerPermittedCallsInHalfOpen())
                .meterRegistry(ExportMetrics.registryOf(metrics))
                .build();
    }

    private ConnectionManager<LogstashConnection> buildConnectionManager(LogstashConnection preConnected) {
        var builder = ConnectionManager.<LogstashConnection>builder(STORAGE_TYPE + "-storage")
                .connectFactory(this::connectToAnyNode)
                .closeAction(LogstashConnection::close)
                .closedExceptionSupplier(() -> new LogstashStorageException("Storage is closed"))
                .propagateMdc(true);
        if (preConnected != null) {
            builder.preConnectedClient(preConnected);
        }
        return builder.build();
    }

    private void checkSettings() {
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException("logstash nodes are not specified");
        }
        for (LogstashNode node : nodes) {
            if (node.getHost() == null || node.getHost().isBlank()) {
                throw new IllegalArgumentException("logstash node host is not specified");
            }
        }
    }
}
