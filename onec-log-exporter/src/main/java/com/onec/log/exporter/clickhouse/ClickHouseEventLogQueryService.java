package com.onec.log.exporter.clickhouse;

import com.onec.log.core.EventLogQueryService;
import com.onec.log.core.exception.StorageException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.core.query.SortField;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * ClickHouse implementation of {@link EventLogQueryService} for searching exported event log items.
 *
 * <p>Builds dynamic SQL queries based on {@link EventLogSearchCriteria} and executes them
 * against the ClickHouse {@code EventLogItems} table. All string filter values are passed
 * via {@link PreparedStatement} parameters to prevent SQL injection.
 *
 * <p>Query execution is wrapped in a {@link CircuitBreaker} to prevent cascading failures
 * when ClickHouse is unavailable.
 *
 * @see EventLogQueryService
 * @see EventLogSearchCriteria
 * @see CircuitBreaker
 */
public class ClickHouseEventLogQueryService implements EventLogQueryService, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClickHouseEventLogQueryService.class);
    private static final String TABLE_NAME = "EventLogItems";

    private final ClickHouseClient client;
    private final CircuitBreaker circuitBreaker;
    private final ExecutorService executorService;
    private final boolean ownsExecutor;
    private final ExportMetrics metrics;
    private final String qualifiedTableName;

    /**
     * Creates a new query service instance.
     *
     * @param client          ClickHouse JDBC client for obtaining connections
     * @param circuitBreaker  circuit breaker protecting against ClickHouse failures
     * @param executorService executor for running async queries (virtual threads recommended)
     * @param metrics         optional export metrics for recording query performance; may be null
     */
    public ClickHouseEventLogQueryService(ClickHouseClient client,
                                          CircuitBreaker circuitBreaker,
                                          ExecutorService executorService,
                                          ExportMetrics metrics) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        this.ownsExecutor = (executorService == null);
        this.executorService = ownsExecutor ? Executors.newVirtualThreadPerTaskExecutor() : executorService;
        this.metrics = metrics;
        String safeName = client.getDatabaseName().replace("\"", "\"\"");
        this.qualifiedTableName = "\"" + safeName + "\".\"" + TABLE_NAME + "\"";
    }

    @Override
    public CompletableFuture<EventLogSearchResult> searchEvents(@NotNull EventLogSearchCriteria criteria) {
        Objects.requireNonNull(criteria, "criteria must not be null");

        return CompletableFuture.supplyAsync(() -> {
            long startNanos = System.nanoTime();
            try {
                EventLogSearchResult result = circuitBreaker.execute(() -> executeSearch(criteria));
                recordQueryMetrics(Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)));
                return result;
            } catch (CircuitBreakerOpenException e) {
                recordQueryErrorMetrics();
                throw new StorageUnavailableException(
                        "ClickHouse is temporarily unavailable: circuit breaker '" + e.getCircuitBreakerName()
                                + "' is open for database " + client.getDatabaseName(), e);
            } catch (StorageException e) {
                recordQueryErrorMetrics();
                throw e;
            } catch (Exception e) {
                recordQueryErrorMetrics();
                throw new StorageException(
                        "Failed to search events in ClickHouse database " + client.getDatabaseName(), e);
            }
        }, executorService);
    }

    @Override
    public CompletableFuture<Long> countEvents(@NotNull EventLogSearchCriteria criteria) {
        Objects.requireNonNull(criteria, "criteria must not be null");

        return CompletableFuture.supplyAsync(() -> {
            long startNanos = System.nanoTime();
            try {
                Long count = circuitBreaker.execute(() -> executeCount(criteria));
                recordQueryMetrics(Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)));
                return count;
            } catch (CircuitBreakerOpenException e) {
                recordQueryErrorMetrics();
                throw new StorageUnavailableException(
                        "ClickHouse is temporarily unavailable: circuit breaker '" + e.getCircuitBreakerName()
                                + "' is open for database " + client.getDatabaseName(), e);
            } catch (StorageException e) {
                recordQueryErrorMetrics();
                throw e;
            } catch (Exception e) {
                recordQueryErrorMetrics();
                throw new StorageException(
                        "Failed to count events in ClickHouse database " + client.getDatabaseName(), e);
            }
        }, executorService);
    }

    private EventLogSearchResult executeSearch(EventLogSearchCriteria criteria) throws SQLException {
        List<Object> whereParams = new ArrayList<>();
        String whereClause = buildWhereClause(criteria, whereParams);
        String countSql = "SELECT COUNT(*) FROM " + qualifiedTableName + whereClause;

        String selectSql = "SELECT FileName, EndPosition, LgfEndPosition, Id, DateTime, TransactionStatus, "
                + "TransactionDate, TransactionNumber, UserUuid, \"User\", Computer, Application, \"Connection\", "
                + "Event, Severity, Comment, MetadataUuid, Metadata, Data, DataPresentation, Server, "
                + "MainPort, AddPort, Session"
                + " FROM " + qualifiedTableName
                + whereClause
                + buildOrderByClause(criteria)
                + " LIMIT ? OFFSET ?";

        log.debug("Executing search: count={}, select={}", countSql, selectSql);

        try (Connection conn = client.getConnection()) {
            long totalCount;
            try (PreparedStatement countPs = conn.prepareStatement(countSql)) {
                setParameters(countPs, whereParams);
                try (ResultSet countRs = countPs.executeQuery()) {
                    totalCount = countRs.next() ? countRs.getLong(1) : 0L;
                }
            }

            List<Object> selectParams = new ArrayList<>(whereParams);
            selectParams.add(criteria.limit());
            selectParams.add(criteria.offset());

            List<EventLogItem> items = new ArrayList<>();
            try (PreparedStatement selectPs = conn.prepareStatement(selectSql)) {
                setParameters(selectPs, selectParams);
                try (ResultSet rs = selectPs.executeQuery()) {
                    while (rs.next()) {
                        items.add(mapRow(rs));
                    }
                }
            }

            return new EventLogSearchResult(items, totalCount, criteria.offset(), criteria.limit());
        } catch (SQLException e) {
            throw new StorageException(
                    "Failed to execute search query in ClickHouse database " + client.getDatabaseName(), e);
        }
    }

    private long executeCount(EventLogSearchCriteria criteria) throws SQLException {
        List<Object> params = new ArrayList<>();
        String whereClause = buildWhereClause(criteria, params);

        String sql = "SELECT COUNT(*) FROM " + qualifiedTableName
                + whereClause;

        log.debug("Executing count query: {}", sql);

        try (Connection conn = client.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {

            setParameters(ps, params);

            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
                return 0L;
            }
        } catch (SQLException e) {
            throw new StorageException(
                    "Failed to execute count query in ClickHouse database " + client.getDatabaseName(), e);
        }
    }

    private String buildWhereClause(EventLogSearchCriteria criteria, List<Object> params) {
        List<String> conditions = new ArrayList<>();

        if (criteria.severity() != null) {
            conditions.add("Severity = ?");
            params.add(criteria.severity().getValue());
        }

        if (criteria.transactionStatus() != null) {
            conditions.add("TransactionStatus = ?");
            params.add(criteria.transactionStatus().getValue());
        }

        if (criteria.user() != null) {
            conditions.add("\"User\" = ?");
            params.add(criteria.user());
        }

        if (criteria.computer() != null) {
            conditions.add("Computer = ?");
            params.add(criteria.computer());
        }

        if (criteria.application() != null) {
            conditions.add("Application = ?");
            params.add(criteria.application());
        }

        if (criteria.event() != null) {
            conditions.add("Event = ?");
            params.add(criteria.event());
        }

        if (criteria.metadata() != null) {
            conditions.add("Metadata = ?");
            params.add(criteria.metadata());
        }

        if (criteria.session() != null) {
            conditions.add("Session = ?");
            params.add(criteria.session());
        }

        if (criteria.connection() != null) {
            conditions.add("\"Connection\" = ?");
            params.add(criteria.connection());
        }

        if (criteria.server() != null) {
            conditions.add("Server = ?");
            params.add(criteria.server());
        }

        if (criteria.comment() != null) {
            conditions.add("Comment LIKE ?");
            params.add("%" + escapeLikePattern(criteria.comment()) + "%");
        }

        if (criteria.data() != null) {
            conditions.add("Data LIKE ?");
            params.add("%" + escapeLikePattern(criteria.data()) + "%");
        }

        if (criteria.dateTimeFrom() != null) {
            conditions.add("DateTime >= ?");
            params.add(criteria.dateTimeFrom());
        }

        if (criteria.dateTimeTo() != null) {
            conditions.add("DateTime <= ?");
            params.add(criteria.dateTimeTo());
        }

        if (conditions.isEmpty()) {
            return "";
        }

        return " WHERE " + String.join(" AND ", conditions);
    }

    private String buildOrderByClause(EventLogSearchCriteria criteria) {
        if (criteria.sortField() == null) {
            return " ORDER BY DateTime DESC";
        }

        String columnName = mapSortFieldToColumn(criteria.sortField());
        String direction = criteria.sortAscending() ? "ASC" : "DESC";

        return " ORDER BY " + columnName + " " + direction;
    }

    private String mapSortFieldToColumn(SortField sortField) {
        return switch (sortField) {
            case DATE_TIME -> "DateTime";
            case SEVERITY -> "Severity";
            case USER -> "\"User\"";
            case COMPUTER -> "Computer";
            case APPLICATION -> "Application";
            case EVENT -> "Event";
            case SESSION -> "Session";
            case METADATA -> "Metadata";
            case CONNECTION -> "\"Connection\"";
            case SERVER -> "Server";
        };
    }

    private void setParameters(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            Object param = params.get(i);
            switch (param) {
                case String s -> ps.setString(i + 1, s);
                case Long l -> ps.setLong(i + 1, l);
                case Integer n -> ps.setInt(i + 1, n);
                case LocalDateTime ldt -> ps.setObject(i + 1, ClickHouseDateTimes.toColumnValue(ldt));
                default -> ps.setObject(i + 1, param);
            }
        }
    }

    private EventLogItem mapRow(ResultSet rs) throws SQLException {
        String fileName = rs.getString("FileName");
        LocalDateTime dateTime = ClickHouseDateTimes.fromColumn(rs, "DateTime");

        return new EventLogItem(
                fileName != null ? fileName : "",
                rs.getLong("EndPosition"),
                rs.getLong("LgfEndPosition"),
                rs.getLong("Id"),
                dateTime != null ? dateTime : LocalDateTime.MIN,
                TransactionStatus.fromValue(rs.getString("TransactionStatus")).orElse(TransactionStatus.NONE),
                ClickHouseDateTimes.fromColumn(rs, "TransactionDate"),
                rs.getLong("TransactionNumber"),
                rs.getString("UserUuid"),
                rs.getString("User"),
                rs.getString("Computer"),
                rs.getString("Application"),
                rs.getLong("Connection"),
                rs.getString("Event"),
                Severity.fromValue(rs.getString("Severity")).orElse(Severity.INFORMATION),
                rs.getString("Comment"),
                rs.getString("MetadataUuid"),
                rs.getString("Metadata"),
                rs.getString("Data"),
                rs.getString("DataPresentation"),
                rs.getString("Server"),
                rs.getInt("MainPort"),
                rs.getInt("AddPort"),
                rs.getLong("Session")
        );
    }

    private static String escapeLikePattern(String value) {
        return value
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private void recordQueryMetrics(long durationMs) {
        if (metrics != null) {
            metrics.recordQuery("clickhouse", durationMs);
        }
    }

    private void recordQueryErrorMetrics() {
        if (metrics != null) {
            metrics.recordQueryError("clickhouse");
        }
    }

    @Override
    public void close() {
        client.close();
        if (ownsExecutor) {
            executorService.close();
        }
        circuitBreaker.close();
    }
}
