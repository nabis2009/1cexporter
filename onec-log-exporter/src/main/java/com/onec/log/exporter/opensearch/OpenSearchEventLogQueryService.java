package com.onec.log.exporter.opensearch;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.onec.log.core.EventLogQueryService;
import com.onec.log.core.exception.StorageException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.core.query.SortField;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.connection.ConnectionManager;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.opensearch.client.json.JsonData;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.SortOrder;
import org.opensearch.client.opensearch._types.query_dsl.BoolQuery;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.CountRequest;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.search.Hit;
import org.opensearch.client.transport.OpenSearchTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * OpenSearch implementation of {@link EventLogQueryService} for searching exported event log items.
 *
 * <p>Builds OpenSearch DSL queries based on {@link EventLogSearchCriteria} and executes them
 * against rotation-based indices. Query execution is wrapped in a {@link CircuitBreaker}
 * to prevent cascading failures when OpenSearch is unavailable.
 *
 * <p>Connection management is delegated to {@link OpenSearchClientFactory} which implements
 * round-robin node selection with exponential backoff on failure.
 *
 * @see EventLogQueryService
 * @see EventLogSearchCriteria
 * @see CircuitBreaker
 */
public class OpenSearchEventLogQueryService implements EventLogQueryService, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchEventLogQueryService.class);

    private static final int DEFAULT_FAILURE_THRESHOLD = 5;
    private static final Duration DEFAULT_CIRCUIT_BREAKER_WAIT = Duration.ofSeconds(30);
    private static final String STORAGE_TYPE = "opensearch";

    private static final String FIELD_DATE_TIME = "dateTime";
    private static final String FIELD_SEVERITY = "severity";
    private static final String FIELD_TRANSACTION_STATUS = "transactionStatus";
    private static final String FIELD_USER = "user";
    private static final String FIELD_COMPUTER = "computer";
    private static final String FIELD_APPLICATION = "application";
    private static final String FIELD_EVENT = "event";
    private static final String FIELD_METADATA = "metadata";
    private static final String FIELD_SESSION = "session";
    private static final String FIELD_CONNECTION = "connection";
    private static final String FIELD_SERVER = "server";
    private static final String FIELD_COMMENT = "comment";
    private static final String FIELD_DATA = "data";

    private static final String CIRCUIT_BREAKER_NAME = "opensearch-query";
    private static final String UNAVAILABLE_MESSAGE = "OpenSearch is temporarily unavailable";

    private final String eventLogItemsIndex;
    private final String separation;
    private final List<OpenSearchNode> nodes;
    private final Duration maxRetryTimeout;
    private final CircuitBreaker circuitBreaker;
    private final ExportMetrics metrics;

    private final boolean ownsExecutor;
    private final ExecutorService ownedExecutor;
    private final AtomicInteger currentNodeIndex = new AtomicInteger(0);
    private final ConnectionManager<OpenSearchClientFactory.ConnectedClient> connectionManager;

    public OpenSearchEventLogQueryService(OpenSearchStorageSettings settings,
                                          CircuitBreaker circuitBreaker,
                                          @Nullable ExportMetrics metrics,
                                          ExecutorService executor) {
        Objects.requireNonNull(settings, "settings must not be null");
        this.nodes = new ArrayList<>(settings.getNodes());
        this.eventLogItemsIndex = OpenSearchClientFactory.fixIndexName(settings.getIndex().toLowerCase());
        this.separation = settings.getSeparation();
        this.maxRetryTimeout = settings.getMaxRetryTimeout();
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        this.metrics = metrics;
        this.ownsExecutor = (executor == null);
        this.ownedExecutor = ownsExecutor ? Executors.newVirtualThreadPerTaskExecutor() : executor;

        if (nodes.isEmpty()) {
            throw new IllegalArgumentException("OpenSearch nodes must not be empty");
        }
        if (eventLogItemsIndex == null || eventLogItemsIndex.isEmpty()) {
            throw new IllegalArgumentException("OpenSearch index name must not be empty");
        }

        this.connectionManager = ConnectionManager.<OpenSearchClientFactory.ConnectedClient>builder(CIRCUIT_BREAKER_NAME)
                .connectFactory(() -> OpenSearchClientFactory.connect(nodes, maxRetryTimeout, currentNodeIndex, "Query service"))
                .closeAction(OpenSearchEventLogQueryService::closeConnectedClient)
                .closedExceptionSupplier(() -> new OpenSearchStorageException("Query service is closed"))
                .asyncExecutor(this.ownedExecutor)
                .build();
    }

    public OpenSearchEventLogQueryService(OpenSearchStorageSettings settings,
                                          CircuitBreaker circuitBreaker,
                                          @Nullable ExportMetrics metrics) {
        this(settings, circuitBreaker, metrics, null);
    }

    public OpenSearchEventLogQueryService(OpenSearchStorageSettings settings,
                                          @Nullable ExportMetrics metrics) {
        this(settings,
                CircuitBreaker.builder(CIRCUIT_BREAKER_NAME)
                        .failureThreshold(DEFAULT_FAILURE_THRESHOLD)
                        .waitDurationInOpenState(DEFAULT_CIRCUIT_BREAKER_WAIT)
                        .permittedCallsInHalfOpen(2)
                        .build(),
                metrics);
    }

    /**
     * Internal constructor for testing purposes.
     */
    OpenSearchEventLogQueryService(OpenSearchStorageSettings settings,
                                   CircuitBreaker circuitBreaker,
                                   @Nullable ExportMetrics metrics,
                                   OpenSearchAsyncClient client,
                                   OpenSearchTransport transport) {
        Objects.requireNonNull(settings, "settings must not be null");
        this.nodes = new ArrayList<>(settings.getNodes());
        this.eventLogItemsIndex = OpenSearchClientFactory.fixIndexName(settings.getIndex().toLowerCase());
        this.separation = settings.getSeparation();
        this.maxRetryTimeout = settings.getMaxRetryTimeout();
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        this.metrics = metrics;
        this.ownsExecutor = true;
        this.ownedExecutor = Executors.newVirtualThreadPerTaskExecutor();

        this.connectionManager = ConnectionManager.<OpenSearchClientFactory.ConnectedClient>builder(CIRCUIT_BREAKER_NAME)
                .connectFactory(() -> OpenSearchClientFactory.connect(nodes, maxRetryTimeout, currentNodeIndex, "Query service"))
                .closeAction(OpenSearchEventLogQueryService::closeConnectedClient)
                .closedExceptionSupplier(() -> new OpenSearchStorageException("Query service is closed"))
                .asyncExecutor(this.ownedExecutor)
                .preConnectedClient(new OpenSearchClientFactory.ConnectedClient(client, null, transport))
                .build();
    }

    private static void closeConnectedClient(OpenSearchClientFactory.ConnectedClient cc) {
        try {
            cc.close();
        } catch (Exception e) {
            log.warn("Error closing OpenSearch transport", e);
        }
    }

    @Override
    public CompletableFuture<EventLogSearchResult> searchEvents(@NotNull EventLogSearchCriteria criteria) {
        Objects.requireNonNull(criteria, "criteria must not be null");
        return connectionManager.connectIfNeeded().thenCompose(_ -> executeSearch(criteria));
    }

    @Override
    public CompletableFuture<Long> countEvents(@NotNull EventLogSearchCriteria criteria) {
        Objects.requireNonNull(criteria, "criteria must not be null");
        return connectionManager.connectIfNeeded().thenCompose(_ -> executeCount(criteria));
    }

    private CompletableFuture<EventLogSearchResult> executeSearch(EventLogSearchCriteria criteria) {
        long startTime = System.currentTimeMillis();
        OpenSearchAsyncClient currentClient = getClientOrFail();

        SearchRequest searchRequest = buildSearchRequest(criteria);

        CompletableFuture<EventLogSearchResult> rejected = rejectIfCircuitBreakerOpen("Search");
        if (rejected != null) {
            return rejected;
        }

        try {
            return currentClient.search(searchRequest, ObjectNode.class)
                    .thenApply(response -> {
                        circuitBreaker.recordSuccess();
                        var totalHits = response.hits().total();
                        long totalCount = totalHits != null ? totalHits.value() : 0L;
                        List<EventLogItem> items = response.hits().hits().stream()
                                .map(this::mapHitToEventLogItem)
                                .filter(Objects::nonNull)
                                .toList();
                        recordQueryMetrics(System.currentTimeMillis() - startTime);
                        return new EventLogSearchResult(items, totalCount, criteria.offset(), criteria.limit());
                    }).exceptionally(ex -> {
                        handleQueryFailure(ex);
                        throw wrapException("Search query failed", ex);
                    });
        } catch (IOException e) {
            handleQueryFailure(e);
            return CompletableFuture.failedFuture(
                    new OpenSearchStorageException("Search query failed", e));
        }
    }

    private CompletableFuture<Long> executeCount(EventLogSearchCriteria criteria) {
        long startTime = System.currentTimeMillis();
        OpenSearchAsyncClient currentClient = getClientOrFail();

        String indexPattern = buildIndexPattern();
        BoolQuery boolQuery = buildBoolQuery(criteria);

        CountRequest countRequest = CountRequest.of(c -> c
                .index(indexPattern)
                .query(q -> q.bool(boolQuery)));

        CompletableFuture<Long> rejected = rejectIfCircuitBreakerOpen("Count");
        if (rejected != null) {
            return rejected;
        }

        try {
            return currentClient.count(countRequest)
                    .thenApply(response -> {
                        circuitBreaker.recordSuccess();
                        recordQueryMetrics(System.currentTimeMillis() - startTime);
                        return response.count();
                    }).exceptionally(ex -> {
                        handleQueryFailure(ex);
                        throw wrapException("Count query failed", ex);
                    });
        } catch (IOException e) {
            handleQueryFailure(e);
            return CompletableFuture.failedFuture(
                    new OpenSearchStorageException("Count query failed", e));
        }
    }

    private OpenSearchAsyncClient getClientOrFail() {
        var connected = connectionManager.getClient();
        if (connected == null) {
            throw new OpenSearchStorageException("OpenSearch client is not connected");
        }
        return connected.asyncClient();
    }

    private SearchRequest buildSearchRequest(EventLogSearchCriteria criteria) {
        String indexPattern = buildIndexPattern();
        BoolQuery boolQuery = buildBoolQuery(criteria);

        return SearchRequest.of(s -> {
            s.index(indexPattern)
                    .query(q -> q.bool(boolQuery))
                    .from(criteria.offset())
                    .size(criteria.limit())
                    .trackTotalHits(t -> t.enabled(true));

            SortField sortField = criteria.sortField();
            SortOrder order = sortField != null && criteria.sortAscending() ? SortOrder.Asc : SortOrder.Desc;
            String field = sortField != null ? mapSortFieldToIndexField(sortField) : FIELD_DATE_TIME;
            s.sort(so -> so.field(f -> f.field(field).order(order)));

            return s;
        });
    }

    // NOTE: TOCTOU race condition exists between isCallPermitted() and the actual request.
    // This is an architectural limitation of the async API — the circuit breaker check and
    // the request execution cannot be performed atomically. The window is small and acceptable:
    // in the worst case, a request may be sent right after the circuit breaker opens, which
    // aligns with the at-least-once delivery semantics of the system.
    @Nullable
    private <T> CompletableFuture<T> rejectIfCircuitBreakerOpen(String queryType) {
        if (!circuitBreaker.isCallPermitted()) {
            recordQueryErrorMetrics();
            log.warn("{} query rejected: circuit breaker is open", queryType);
            return CompletableFuture.failedFuture(
                    new StorageUnavailableException(UNAVAILABLE_MESSAGE,
                            new CircuitBreakerOpenException(circuitBreaker.getName(), Duration.ZERO)));
        }
        return null;
    }

    private void handleQueryFailure(Throwable ex) {
        circuitBreaker.recordFailure();
        recordQueryErrorMetrics();
        connectionManager.resetOnConnectionError(ex, OpenSearchClientFactory::isConnectionError);
    }

    private String buildIndexPattern() {
        if (separation == null || separation.isBlank()
                || (!separation.equals("H") && !separation.equals("D") && !separation.equals("M"))) {
            return eventLogItemsIndex + "-all";
        }
        return eventLogItemsIndex + "-*";
    }

    private BoolQuery buildBoolQuery(EventLogSearchCriteria criteria) {
        List<Query> filters = new ArrayList<>();

        addEnumTermsFilter(filters, FIELD_SEVERITY, criteria.severity());
        addEnumTermsFilter(filters, FIELD_TRANSACTION_STATUS, criteria.transactionStatus());

        addTermFilter(filters, FIELD_USER, criteria.user());
        addTermFilter(filters, FIELD_COMPUTER, criteria.computer());
        addTermFilter(filters, FIELD_APPLICATION, criteria.application());
        addTermFilter(filters, FIELD_EVENT, criteria.event());
        addTermFilter(filters, FIELD_METADATA, criteria.metadata());
        addTermFilter(filters, FIELD_SERVER, criteria.server());

        addLongTermFilter(filters, FIELD_SESSION, criteria.session());
        addLongTermFilter(filters, FIELD_CONNECTION, criteria.connection());

        addMatchPhraseFilter(filters, FIELD_COMMENT, criteria.comment());
        addMatchPhraseFilter(filters, FIELD_DATA, criteria.data());

        addDateTimeRangeFilters(filters, criteria);

        return BoolQuery.of(b -> b.filter(filters));
    }

    private static void addEnumTermsFilter(List<Query> filters, String field, @Nullable Enum<?> value) {
        if (value == null) {
            return;
        }
        String displayValue = switch (value) {
            case Severity s -> s.getValue();
            case TransactionStatus ts -> ts.getValue();
            default -> value.name();
        };
        List<FieldValue> values = List.of(FieldValue.of(displayValue), FieldValue.of(value.name()));
        filters.add(Query.of(q -> q.terms(t -> t.field(field).terms(ts -> ts.value(values)))));
    }

    private static void addTermFilter(List<Query> filters, String field, @Nullable String value) {
        if (value != null) {
            filters.add(Query.of(q -> q.term(t -> t.field(field).value(FieldValue.of(value)))));
        }
    }

    private static void addLongTermFilter(List<Query> filters, String field, @Nullable Long value) {
        if (value != null) {
            filters.add(Query.of(q -> q.term(t -> t.field(field).value(FieldValue.of(value)))));
        }
    }

    private static void addMatchPhraseFilter(List<Query> filters, String field, @Nullable String value) {
        if (value != null) {
            filters.add(Query.of(q -> q.matchPhrase(m -> m.field(field).query(value))));
        }
    }

    // OpenSearch client 3.x uses generic RangeQuery with JsonData (no typed .date() builder like ES 9.x client)
    private static void addDateTimeRangeFilters(List<Query> filters, EventLogSearchCriteria criteria) {
        if (criteria.dateTimeFrom() != null) {
            String from = criteria.dateTimeFrom().toInstant(ZoneOffset.UTC).toString();
            filters.add(Query.of(q -> q.range(r -> r.field(FIELD_DATE_TIME).gte(JsonData.of(from)))));
        }
        if (criteria.dateTimeTo() != null) {
            String to = criteria.dateTimeTo().toInstant(ZoneOffset.UTC).toString();
            filters.add(Query.of(q -> q.range(r -> r.field(FIELD_DATE_TIME).lte(JsonData.of(to)))));
        }
    }

    private static String mapSortFieldToIndexField(SortField sortField) {
        return switch (sortField) {
            case DATE_TIME -> FIELD_DATE_TIME;
            case SEVERITY -> FIELD_SEVERITY;
            case USER -> FIELD_USER;
            case COMPUTER -> FIELD_COMPUTER;
            case APPLICATION -> FIELD_APPLICATION;
            case EVENT -> FIELD_EVENT;
            case SESSION -> FIELD_SESSION;
            case METADATA -> FIELD_METADATA;
            case CONNECTION -> FIELD_CONNECTION;
            case SERVER -> FIELD_SERVER;
        };
    }

    private EventLogItem mapHitToEventLogItem(Hit<ObjectNode> hit) {
        ObjectNode source = hit.source();
        if (source == null) {
            log.warn("Search hit has null source: id={}", hit.id());
            return null;
        }

        String fileName = getTextValue(source, "fileName");
        LocalDateTime dateTime = parseDateTimeField(source, FIELD_DATE_TIME);
        Severity severity = parseSeverity(source);

        return new EventLogItem(
                fileName != null ? fileName : "",
                getLongValue(source, "endPosition"),
                getLongValue(source, "lgfEndPosition"),
                getLongValue(source, "Id"),
                dateTime != null ? dateTime : LocalDateTime.MIN,
                parseTransactionStatus(source),
                parseDateTimeField(source, "transactionDateTime"),
                getLongValue(source, "transactionNumber"),
                getTextValue(source, "userUuid"),
                getTextValue(source, FIELD_USER),
                getTextValue(source, FIELD_COMPUTER),
                getTextValue(source, FIELD_APPLICATION),
                getLongValue(source, FIELD_CONNECTION),
                getTextValue(source, FIELD_EVENT),
                severity != null ? severity : Severity.INFORMATION,
                getTextValue(source, FIELD_COMMENT),
                getTextValue(source, "metadataUuid"),
                getTextValue(source, FIELD_METADATA),
                getTextValue(source, FIELD_DATA),
                getTextValue(source, "dataPresentation"),
                getTextValue(source, FIELD_SERVER),
                getIntValue(source, "mainPort"),
                getIntValue(source, "addPort"),
                getLongValue(source, FIELD_SESSION)
        );
    }

    @Nullable
    private static String getTextValue(ObjectNode node, String fieldName) {
        var field = node.get(fieldName);
        if (field == null || field.isNull()) {
            return null;
        }
        return field.asText();
    }

    private static long getLongValue(ObjectNode node, String fieldName) {
        var field = node.get(fieldName);
        if (field == null || field.isNull()) {
            return 0L;
        }
        return field.asLong();
    }

    private static int getIntValue(ObjectNode node, String fieldName) {
        var field = node.get(fieldName);
        if (field == null || field.isNull()) {
            return 0;
        }
        return field.asInt();
    }

    @Nullable
    private static LocalDateTime parseDateTimeField(ObjectNode node, String fieldName) {
        var field = node.get(fieldName);
        if (field == null || field.isNull()) {
            return null;
        }

        String text = field.asText();
        if (text == null || text.isEmpty()) {
            return null;
        }

        try {
            if (field.isNumber()) {
                return LocalDateTime.ofInstant(Instant.ofEpochMilli(field.asLong()), ZoneOffset.UTC);
            }
            Instant instant = Instant.parse(text);
            return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        } catch (Exception _) {
            try {
                return LocalDateTime.parse(text);
            } catch (Exception _) {
                log.debug("Failed to parse dateTime field '{}': {}", fieldName, text);
                return null;
            }
        }
    }

    @Nullable
    private static Severity parseSeverity(ObjectNode node) {
        String value = getTextValue(node, FIELD_SEVERITY);
        if (value == null) {
            return null;
        }
        return Severity.fromValue(value).orElse(null);
    }

    private static TransactionStatus parseTransactionStatus(ObjectNode node) {
        String value = getTextValue(node, FIELD_TRANSACTION_STATUS);
        return TransactionStatus.fromValue(value).orElse(TransactionStatus.NONE);
    }

    @Override
    public void close() {
        connectionManager.close();
        if (ownsExecutor) {
            ownedExecutor.close();
        }
        circuitBreaker.close();
    }

    // --- Metrics ---

    private void recordQueryMetrics(long durationMs) {
        if (metrics != null) {
            metrics.recordQuery(STORAGE_TYPE, durationMs);
        }
    }

    private void recordQueryErrorMetrics() {
        if (metrics != null) {
            metrics.recordQueryError(STORAGE_TYPE);
        }
    }

    // --- Exception wrapping ---

    private static RuntimeException wrapException(String message, Throwable ex) {
        Throwable cause = ex instanceof java.util.concurrent.CompletionException ? ex.getCause() : ex;
        if (cause instanceof CircuitBreakerOpenException cbe) {
            return new StorageUnavailableException(UNAVAILABLE_MESSAGE, cbe);
        }
        if (cause instanceof StorageException se) {
            return se;
        }
        return new OpenSearchStorageException(message, cause);
    }
}
