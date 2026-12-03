package com.onec.log.exporter.clickhouse;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOwner;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.ExponentialBackoffRetry;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.exporter.retry.RetryStrategy;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

public class ClickHouseStorage implements EventLogWriter, EventLogPositionReader,
        EventLogPositionWriter, CircuitBreakerOwner {

    private static final String TABLE_NAME = "EventLogItems";
    private static final String CURSOR_TABLE_NAME = "EventLogCursors";
    private static final LocalDateTime MIN_DATE = LocalDateTime.of(1970, 1, 1, 0, 0);
    private static final int DEFAULT_MAX_CONCURRENT_WRITES = 20;
    private static final int DEFAULT_FAILURE_THRESHOLD = 5;
    private static final Duration DEFAULT_WAIT_DURATION = Duration.ofSeconds(30);
    private static final int DEFAULT_PERMITTED_CALLS_IN_HALF_OPEN = 2;
    private static final int DEFAULT_READ_RETRY_ATTEMPTS = 3;
    private static final long DEFAULT_READ_RETRY_DELAY_MS = 1000;

    private final Logger logger;
    private final ExecutorService executorService;
    private final boolean ownsExecutor;
    private final Semaphore writeConcurrencyLimit;
    private final ClickHouseClient client;
    private final ClickHouseSchemaManager schemaManager;
    private final AtomicBoolean schemaReady = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CircuitBreaker circuitBreaker;
    private final RetryStrategy readRetry;
    private final ExportMetrics metrics;
    private final String insertSql;
    private final String readPositionSql;
    private final String savePositionSql;
    /** Per-exporter isolation discriminator; {@code ""} (never null) when isolation is not applicable. */
    private final String storageQualifier;

    public ClickHouseStorage(String connectionString) {
        this(builder(connectionString));
    }

    private ClickHouseStorage(Builder b) {
        this.logger = b.logger != null ? b.logger : LoggerFactory.getLogger(ClickHouseStorage.class);
        this.ownsExecutor = (b.executorService == null);
        this.executorService = ownsExecutor ? Executors.newVirtualThreadPerTaskExecutor() : b.executorService;
        int configuredConcurrency = b.maxConcurrentWrites > 0
                ? b.maxConcurrentWrites : DEFAULT_MAX_CONCURRENT_WRITES;
        this.client = new ClickHouseClient(b.connectionString, b.poolSettings,
                ExportMetrics.registryOf(b.metrics));
        int concurrency = clampToPool(configuredConcurrency, this.client, this.logger);
        this.writeConcurrencyLimit = new Semaphore(concurrency);
        this.schemaManager = new ClickHouseSchemaManager(TABLE_NAME, this.logger);
        this.metrics = b.metrics;
        this.circuitBreaker = CircuitBreaker.builder("clickhouse-storage")
                .failureThreshold(b.failureThreshold)
                .waitDurationInOpenState(b.waitDuration)
                .permittedCallsInHalfOpen(b.permittedCallsInHalfOpen)
                .build();
        this.readRetry = new ExponentialBackoffRetry(b.readRetryAttempts, b.readRetryDelayMs, this.logger);
        this.storageQualifier = b.storageQualifier != null ? b.storageQualifier : "";
        this.insertSql = buildInsertSql();
        this.readPositionSql = buildReadPositionSql();
        this.savePositionSql = buildSavePositionSql();
        this.logger.info("ClickHouseStorage initialized: maxConcurrentWrites={} (configured {}), "
                        + "poolMaxSize={}, ownsExecutor={}",
                         concurrency, configuredConcurrency, this.client.getEffectiveMaxPoolSize(),
                         ownsExecutor);
    }

    /**
     * Caps write concurrency at what the connection pool can actually serve, reserving one
     * connection for the cursor.
     *
     * <p>The semaphore and the pool are sized independently and by different owners: the semaphore
     * belongs to this storage instance, the pool is shared per {@code (url, database)} and created
     * by whoever asked first. Letting more writers through than the pool has connections does not
     * increase throughput — it converts the excess into {@code getConnection()} waits of up to
     * {@code poolConnectionTimeoutMs} (30 s by default), which surface as {@code SQLException} and
     * are counted by the circuit breaker as backend failures. A perfectly healthy ClickHouse can
     * open the breaker that way.
     *
     * <p>The reserved connection is not cosmetic: {@code readEventLogPositionAsync} and
     * {@code saveEventLogPositionAsync} take connections <em>outside</em> the semaphore, so a
     * semaphore equal to the pool starves the cursor rather than the writers.
     *
     * <p>Not enough when several storages share one pool — the reserve is per instance while the
     * pool is not. That case cannot be capped from here (each instance sees only its own
     * concurrency), so it is reported instead, with the ref count in the message.
     */
    static int clampToPool(int configured, ClickHouseClient client, Logger logger) {
        int poolSize = client.getEffectiveMaxPoolSize();
        int refCount = client.getPoolRefCount();
        int allowed = Math.max(1, poolSize - 1);

        if (configured > allowed) {
            logger.warn("maxConcurrentWrites={} exceeds what the pool can serve; capping at {} "
                            + "(pool maximumPoolSize={}, one connection reserved for cursor reads/writes "
                            + "which bypass the semaphore). The pool is shared per (url, database) and is "
                            + "currently used by {} storage instance(s); raise onec.log.clickhouse.pool-max-size "
                            + "if this limits throughput.",
                    configured, allowed, poolSize, refCount);
            return allowed;
        }
        if (refCount > 1 && (long) refCount * configured > poolSize) {
            logger.warn("{} storage instances share the ClickHouse pool for database '{}' with "
                            + "maximumPoolSize={}, but each allows up to {} concurrent writes ({} total). "
                            + "Writers will queue on getConnection() and may trip the circuit breaker while "
                            + "ClickHouse is healthy; raise onec.log.clickhouse.pool-max-size or lower "
                            + "maxConcurrentWrites.",
                    refCount, client.getDatabaseName(), poolSize, configured, refCount * configured);
        }
        return configured;
    }

    record Dependencies(ClickHouseClient client, ClickHouseSchemaManager schemaManager,
                        CircuitBreaker circuitBreaker, RetryStrategy readRetry,
                        ExportMetrics metrics, Logger logger, ExecutorService executorService) {}

    ClickHouseStorage(Dependencies deps) {
        this(deps, DEFAULT_MAX_CONCURRENT_WRITES);
    }

    ClickHouseStorage(Dependencies deps, int maxConcurrentWrites) {
        this.logger = deps.logger != null ? deps.logger : LoggerFactory.getLogger(ClickHouseStorage.class);
        this.client = Objects.requireNonNull(deps.client, "client must not be null");
        this.schemaManager = Objects.requireNonNull(deps.schemaManager, "schemaManager must not be null");
        this.circuitBreaker = Objects.requireNonNull(deps.circuitBreaker, "circuitBreaker must not be null");
        this.readRetry = Objects.requireNonNull(deps.readRetry, "readRetry must not be null");
        this.metrics = deps.metrics;
        this.ownsExecutor = (deps.executorService == null);
        this.executorService = ownsExecutor ? Executors.newVirtualThreadPerTaskExecutor() : deps.executorService;
        this.writeConcurrencyLimit = new Semaphore(maxConcurrentWrites > 0 ? maxConcurrentWrites : DEFAULT_MAX_CONCURRENT_WRITES);
        this.storageQualifier = "";
        this.insertSql = buildInsertSql();
        this.readPositionSql = buildReadPositionSql();
        this.savePositionSql = buildSavePositionSql();
    }

    public static Builder builder(String connectionString) {
        return new Builder(connectionString);
    }

    /** @apiNote Exposed for tests: the effective write concurrency is otherwise unobservable. */
    int availableWritePermits() {
        return writeConcurrencyLimit.availablePermits();
    }

    public static final class Builder {
        private final String connectionString;
        private Logger logger;
        private ExportMetrics metrics;
        private int maxConcurrentWrites = DEFAULT_MAX_CONCURRENT_WRITES;
        private ExecutorService executorService;
        private int failureThreshold = DEFAULT_FAILURE_THRESHOLD;
        private Duration waitDuration = DEFAULT_WAIT_DURATION;
        private int permittedCallsInHalfOpen = DEFAULT_PERMITTED_CALLS_IN_HALF_OPEN;
        private int readRetryAttempts = DEFAULT_READ_RETRY_ATTEMPTS;
        private long readRetryDelayMs = DEFAULT_READ_RETRY_DELAY_MS;
        private ClickHouseClient.PoolSettings poolSettings = ClickHouseClient.PoolSettings.DEFAULT;
        private String storageQualifier;

        private Builder(String connectionString) {
            this.connectionString = Objects.requireNonNull(connectionString, "connectionString must not be null");
        }

        public Builder logger(Logger logger) {
            this.logger = logger;
            return this;
        }

        public Builder metrics(ExportMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public Builder maxConcurrentWrites(int maxConcurrentWrites) {
            this.maxConcurrentWrites = maxConcurrentWrites;
            return this;
        }

        public Builder executorService(ExecutorService executorService) {
            this.executorService = executorService;
            return this;
        }

        public Builder failureThreshold(int failureThreshold) {
            this.failureThreshold = failureThreshold;
            return this;
        }

        public Builder waitDuration(Duration waitDuration) {
            this.waitDuration = Objects.requireNonNull(waitDuration, "waitDuration must not be null");
            return this;
        }

        public Builder permittedCallsInHalfOpen(int permittedCallsInHalfOpen) {
            this.permittedCallsInHalfOpen = permittedCallsInHalfOpen;
            return this;
        }

        public Builder readRetryAttempts(int readRetryAttempts) {
            this.readRetryAttempts = readRetryAttempts;
            return this;
        }

        public Builder readRetryDelayMs(long readRetryDelayMs) {
            this.readRetryDelayMs = readRetryDelayMs;
            return this;
        }

        public Builder poolSettings(ClickHouseClient.PoolSettings poolSettings) {
            this.poolSettings = poolSettings;
            return this;
        }

        /**
         * Sets the per-exporter isolation discriminator (see {@code ExporterKey#storageQualifier()}).
         * Written into the {@code StorageQualifier} column of the data and cursor tables so several
         * info bases that share a {@code databaseName} (one physical ClickHouse database) keep
         * independent cursors and remain distinguishable in queries.
         */
        public Builder storageQualifier(String storageQualifier) {
            this.storageQualifier = storageQualifier;
            return this;
        }

        public ClickHouseStorage build() {
            return new ClickHouseStorage(this);
        }
    }

    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(
                    new ClickHouseStorageException("Storage is closed"));
        }
        return MdcContextManager.runWithMdc(() -> {
            try {
                circuitBreaker.execute(() -> {
                    writeWithConcurrencyLimit(entities);
                    return null;
                });
            } catch (CircuitBreakerOpenException e) {
                int itemCount = entities != null ? entities.size() : 0;
                String message = String.format(
                    "Circuit breaker rejected write of %d items: %s", itemCount, e.getMessage());
                throw new CompletionException(message, e);
            } catch (Exception e) {
                throw handleWriteException(e, entities);
            }
        }, executorService);
    }

    private void writeWithConcurrencyLimit(List<EventLogItem> entities) throws SQLException, InterruptedException {
        writeConcurrencyLimit.acquire();
        try {
            writeEventLogDataSync(entities);
        } finally {
            writeConcurrencyLimit.release();
        }
    }

    private CompletionException handleWriteException(Exception e, List<EventLogItem> entities) {
        if (e instanceof InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new CompletionException("Write operation was interrupted", ie);
        }
        if (e instanceof SQLException se) {
            int entityCount = entities != null ? entities.size() : 0;
            String message = String.format(
                "Failed to write %d event log items to ClickHouse database %s asynchronously (SQLState=%s, ErrorCode=%d)",
                entityCount,
                client.getDatabaseName(),
                se.getSQLState(),
                se.getErrorCode()
            );
            return new CompletionException(message, se);
        }
        return new CompletionException("Unexpected error during write", e);
    }

    @Override
    public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        return MdcContextManager.supplyWithMdc(() -> {
            try {
                return readRetry.execute(() -> {
                    ensureSchema();
                    return circuitBreaker.execute(this::readEventLogPositionSync);
                }, closed::get);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CompletionException("Read position operation was interrupted", e);
            } catch (RetryExhaustedException e) {
                throw handleReadRetryExhausted(e);
            } catch (Exception e) {
                throw new CompletionException(
                    String.format("Failed to read event log position from ClickHouse database %s",
                        client.getDatabaseName()), e);
            }
        }, executorService);
    }

    private CompletionException handleReadRetryExhausted(RetryExhaustedException e) {
        if (e.getCause() instanceof CircuitBreakerOpenException) {
            return new CompletionException(
                String.format("Circuit breaker is open, cannot read position from ClickHouse database %s",
                    client.getDatabaseName()), e);
        }
        return new CompletionException(
            String.format("Failed to read event log position from ClickHouse database %s after retries",
                client.getDatabaseName()), e);
    }

    private EventLogPosition readEventLogPositionSync() throws SQLException {
        try (java.sql.Connection conn = client.getConnection();
             PreparedStatement ps = conn.prepareStatement(readPositionSql)) {
            ps.setString(1, storageQualifier);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new EventLogPosition(
                        rs.getString("FileName"),
                        rs.getLong("EndPosition"),
                        rs.getLong("LgfEndPosition"),
                        rs.getLong("Id")
                    );
                }
            }
        }
        return null;
    }

    private void writeEventLogDataSync(List<EventLogItem> entities) throws SQLException {
        if (entities == null || entities.isEmpty()) {
            return;
        }

        ensureSchema();

        try (java.sql.Connection conn = client.getConnection()) {
            boolean supportsTransactions = false;
            try {
                supportsTransactions = conn.getMetaData().supportsTransactions();
                if (supportsTransactions) {
                    conn.setAutoCommit(false);
                }
            } catch (SQLException e) {
                logger.debug("Failed to check transaction support, proceeding without transactions: {}", e.getMessage());
            }

            // Cursor persistence is no longer coupled to the data write. The exporter drives
            // it via saveEventLogPositionAsync from a gap-free watermark to avoid out-of-order
            // cursor advancement under concurrent batch writes.

            if (!supportsTransactions) {
                prepareAndExecuteBatch(conn, entities);
                return;
            }

            try {
                prepareAndExecuteBatch(conn, entities);
                conn.commit();
                logger.debug("Transaction committed successfully for {} items", entities.size());
            } catch (SQLException e) {
                try {
                    conn.rollback();
                    logger.warn("Transaction rolled back due to error: {}", e.getMessage());
                } catch (SQLException rollbackEx) {
                    logger.error("Failed to rollback transaction: {}", rollbackEx.getMessage());
                }
                throw e;
            }
        }

    }

    /** Prepares and executes the insert batch for the given items on the supplied connection. */
    private void prepareAndExecuteBatch(java.sql.Connection conn, List<EventLogItem> entities) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            for (EventLogItem item : entities) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new SQLException("Thread interrupted during batch preparation");
                }
                setStatementParameters(ps, item);
                ps.addBatch();
            }
            executeBatch(ps, entities.size());
        }
    }

    private void setStatementParameters(PreparedStatement ps, EventLogItem item) throws SQLException {
        int i = 1;
        setStringParameter(ps, i++, item.getFileName());
        ps.setLong(i++, item.getEndPosition());
        ps.setLong(i++, item.getLgfEndPosition());
        ps.setLong(i++, item.getId());
        ps.setObject(i++, ClickHouseDateTimes.toColumnValue(item.getDateTime()));
        setStringParameter(ps, i++, item.getTransactionStatus().getValue());
        ps.setObject(i++, ClickHouseDateTimes.toColumnValue(getSafeTransactionDateTime(item)));
        ps.setLong(i++, item.getTransactionNumber());
        setStringParameter(ps, i++, item.getUserUuid());
        setStringParameter(ps, i++, item.getUser());
        setStringParameter(ps, i++, item.getComputer());
        setStringParameter(ps, i++, item.getApplication());
        ps.setLong(i++, item.getConnection());
        setStringParameter(ps, i++, item.getEvent());
        setStringParameter(ps, i++, item.getSeverity().getValue());
        setStringParameter(ps, i++, item.getComment());
        setStringParameter(ps, i++, item.getMetadataUuid());
        setStringParameter(ps, i++, item.getMetadata());
        setStringParameter(ps, i++, item.getData());
        setStringParameter(ps, i++, item.getDataPresentation());
        setStringParameter(ps, i++, item.getServer());
        ps.setInt(i++, item.getMainPort());
        ps.setInt(i++, item.getAddPort());
        ps.setLong(i++, item.getSession());
        ps.setString(i, storageQualifier);
    }

    private void setStringParameter(PreparedStatement ps, int index, String value) throws SQLException {
        ps.setString(index, value != null ? value : "");
    }

    private LocalDateTime getSafeTransactionDateTime(EventLogItem item) {
        LocalDateTime tranDate = item.getTransactionDateTime();
        if (tranDate == null || tranDate.equals(LocalDateTime.MIN)) {
            return MIN_DATE;
        }
        return tranDate;
    }

    /**
     * Runs the insert, naming the driver's reason if ClickHouse does not accept it.
     *
     * <p>The rethrown exception keeps the driver's SQLState and error code and repeats its message:
     * with the spill buffer on, the batch is logged by the spill's one-line WARN, which prints this
     * message and no stack trace, so a wrapper without the reason would leave the operator guessing.
     */
    private void executeBatch(PreparedStatement ps, int batchSize) throws SQLException {
        try {
            ps.executeBatch();
            logger.debug("{} items were being written to {}", batchSize, client.getDatabaseName());
        } catch (SQLException ex) {
            throw new SQLException("Failed to write %d event log items to ClickHouse database %s: %s (SQLState=%s, ErrorCode=%d)"
                    .formatted(batchSize, client.getDatabaseName(), ex.getMessage(), ex.getSQLState(),
                            ex.getErrorCode()),
                    ex.getSQLState(), ex.getErrorCode(), ex);
        }
    }

    @Override
    public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
        Objects.requireNonNull(position, "position must not be null");
        if (closed.get()) {
            return CompletableFuture.failedFuture(
                    new ClickHouseStorageException("Storage is closed"));
        }
        return MdcContextManager.runWithMdc(() -> {
            try {
                ensureSchema();
                circuitBreaker.execute(() -> {
                    try (java.sql.Connection conn = client.getConnection()) {
                        saveEventLogPositionSync(conn, position);
                    }
                    return null;
                });
            } catch (CircuitBreakerOpenException e) {
                throw new CompletionException(
                        "Circuit breaker is open, cannot persist cursor position", e);
            } catch (Exception e) {
                throw new CompletionException(
                        "Failed to persist cursor position to ClickHouse database "
                                + client.getDatabaseName(), e);
            }
        }, executorService);
    }

    private void saveEventLogPositionSync(java.sql.Connection conn, EventLogPosition position) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(savePositionSql)) {
            ps.setString(1, position.getFileName());
            ps.setLong(2, position.getEndPosition());
            ps.setLong(3, position.getLgfEndPosition());
            ps.setLong(4, position.getId());
            ps.setString(5, storageQualifier);
            ps.executeUpdate();
        }
    }

    private final Object schemaLock = new Object();

    private void ensureSchema() throws SQLException {
        if (schemaReady.get()) {
            return;
        }
        synchronized (schemaLock) {
            if (schemaReady.get()) {
                return;
            }
            schemaManager.ensureSchema(client);
            schemaManager.ensureCursorSchema(client, CURSOR_TABLE_NAME);
            schemaReady.set(true);
        }
    }

    private String buildInsertSql() {
        return "INSERT INTO \"%s\".\"%s\" (FileName, EndPosition, LgfEndPosition, Id, DateTime, TransactionStatus, TransactionDate, TransactionNumber, UserUuid, \"User\", Computer, Application, \"Connection\", Event, Severity, Comment, MetadataUuid, Metadata, Data, DataPresentation, Server, MainPort, AddPort, Session, StorageQualifier) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                .formatted(client.getDatabaseName(), TABLE_NAME);
    }

    private String buildReadPositionSql() {
        // Order by the monotonic Id (matches ReplacingMergeTree(Id) versioning), so the highest
        // persisted watermark wins regardless of same-second save collisions. The StorageQualifier
        // filter selects this exporter's cursor row (default '' when isolation is not applicable).
        return "SELECT FileName, EndPosition, LgfEndPosition, Id FROM \"%s\".\"%s\" FINAL WHERE StorageQualifier = ? ORDER BY Id DESC LIMIT 1"
                .formatted(client.getDatabaseName(), CURSOR_TABLE_NAME);
    }

    private String buildSavePositionSql() {
        return "INSERT INTO \"%s\".\"%s\" (FileName, EndPosition, LgfEndPosition, Id, StorageQualifier, Updated) VALUES (?, ?, ?, ?, ?, now())"
                .formatted(client.getDatabaseName(), CURSOR_TABLE_NAME);
    }


    @Override
    public void close() throws Exception {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        client.close();
        if (ownsExecutor) {
            executorService.close();
            logger.info("ClickHouseStorage ExecutorService shut down.");
        }
        circuitBreaker.close();
    }

    @Override
    public CircuitBreaker getCircuitBreaker() {
        return circuitBreaker;
    }
}
