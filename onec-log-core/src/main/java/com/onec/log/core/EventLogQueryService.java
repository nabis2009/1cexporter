package com.onec.log.core;

import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;

/**
 * Service Provider Interface for querying exported 1C:Enterprise event log items.
 *
 * <p>This interface defines the contract for ad-hoc search queries against events
 * that have already been exported to a storage backend (ClickHouse, Elasticsearch, etc.).
 *
 * <p>All operations are asynchronous and return {@link CompletableFuture}. Implementations
 * should complete the future exceptionally with
 * {@link com.onec.log.core.exception.StorageException} when storage backend communication fails.
 *
 * @see EventLogSearchCriteria
 * @see EventLogSearchResult
 * @see EventLogWriter
 */
public interface EventLogQueryService {

    /**
     * Searches for event log items matching the given criteria.
     *
     * <p>Results are paginated according to {@link EventLogSearchCriteria#offset()}
     * and {@link EventLogSearchCriteria#limit()}. Use {@link EventLogSearchResult#hasMore()}
     * to check if additional pages are available.
     *
     * @param criteria the search and pagination parameters; must not be null
     * @return a future containing the paginated search result
     * @throws com.onec.log.core.exception.StorageException if the storage backend is unavailable
     */
    CompletableFuture<EventLogSearchResult> searchEvents(@NotNull EventLogSearchCriteria criteria);

    /**
     * Counts the total number of event log items matching the given criteria.
     *
     * <p>This method is designed for lightweight queries where the actual event data
     * is not needed. Implementations should use an optimized count query
     * (e.g., {@code SELECT COUNT(*)} instead of {@code SELECT *}) to avoid
     * the overhead of fetching and deserializing event rows.
     *
     * <p>Pagination fields in the criteria ({@code offset}, {@code limit}) are ignored.
     *
     * @param criteria the search parameters; must not be null
     * @return a future containing the count of matching events
     * @throws com.onec.log.core.exception.StorageException if the storage backend is unavailable
     */
    CompletableFuture<Long> countEvents(@NotNull EventLogSearchCriteria criteria);
}
