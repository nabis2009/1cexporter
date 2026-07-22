package com.onec.log.core.query;

import com.onec.log.model.EventLogItem;

import java.util.List;
import java.util.Objects;

/**
 * Paginated result of an event log search query.
 *
 * <p>The {@code items} list is defensively copied to ensure immutability.
 * Use {@link #hasMore()} to determine if more results are available beyond the current page.
 *
 * @param items      the event log items in this page; never null, may be empty
 * @param totalCount total number of matching events across all pages
 * @param offset     zero-based offset of the first item in this page
 * @param limit      maximum page size that was requested
 * @see EventLogSearchCriteria
 * @see com.onec.log.core.EventLogQueryService
 */
public record EventLogSearchResult(
        List<EventLogItem> items,
        long totalCount,
        int offset,
        int limit
) {

    public EventLogSearchResult {
        Objects.requireNonNull(items, "items must not be null");
        items = List.copyOf(items);
        if (totalCount < 0) {
            throw new IllegalArgumentException("totalCount must be >= 0, got: " + totalCount);
        }
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0, got: " + offset);
        }
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be > 0, got: " + limit);
        }
    }

    /**
     * Returns {@code true} if there are more results beyond the current page.
     *
     * @return whether additional pages of results exist
     */
    public boolean hasMore() {
        return offset + items.size() < totalCount;
    }

    /**
     * Creates an empty result with zero total count.
     *
     * @param offset the requested offset
     * @param limit  the requested limit
     * @return an empty search result
     */
    public static EventLogSearchResult empty(int offset, int limit) {
        return new EventLogSearchResult(List.of(), 0, offset, limit);
    }
}
