package com.onec.log.core.query;

import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;

import java.time.LocalDateTime;

/**
 * Immutable search criteria for querying exported 1C:Enterprise event log items.
 *
 * <p>All filter fields are nullable. A {@code null} value means the filter is not applied.
 * Multiple non-null filters are combined with AND logic.
 *
 * <p>Pagination is controlled by {@code offset} and {@code limit}. The {@code limit}
 * must be between 1 and {@value #MAX_LIMIT} inclusive. The {@code offset} must be non-negative.
 *
 * @param dateTimeFrom  include events at or after this timestamp (inclusive)
 * @param dateTimeTo    include events at or before this timestamp (inclusive)
 * @param severity      filter by event severity level
 * @param transactionStatus filter by transaction status
 * @param user          filter by user name (exact match)
 * @param computer      filter by computer name (exact match)
 * @param application   filter by application name (exact match)
 * @param event         filter by event type (exact match)
 * @param comment       filter by comment substring
 * @param metadata      filter by metadata name (exact match)
 * @param data          filter by data substring
 * @param session       filter by session ID
 * @param connection    filter by connection ID
 * @param server        filter by server name (exact match)
 * @param offset        zero-based offset for pagination
 * @param limit         maximum number of items to return (1..1000)
 * @param sortField     field to sort by, or {@code null} for default ordering
 * @param sortAscending sort direction; {@code true} for ascending, {@code false} for descending
 * @see EventLogSearchResult
 * @see com.onec.log.core.EventLogQueryService
 */
public record EventLogSearchCriteria(
        LocalDateTime dateTimeFrom,
        LocalDateTime dateTimeTo,
        Severity severity,
        TransactionStatus transactionStatus,
        String user,
        String computer,
        String application,
        String event,
        String comment,
        String metadata,
        String data,
        Long session,
        Long connection,
        String server,
        int offset,
        int limit,
        SortField sortField,
        boolean sortAscending
) {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 1000;

    public EventLogSearchCriteria {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0, got: " + offset);
        }
        if (limit <= 0 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException(
                    "limit must be between 1 and " + MAX_LIMIT + ", got: " + limit);
        }
        if (dateTimeFrom != null && dateTimeTo != null && dateTimeFrom.isAfter(dateTimeTo)) {
            throw new IllegalArgumentException(
                    "dateTimeFrom must not be after dateTimeTo: " + dateTimeFrom + " > " + dateTimeTo);
        }
    }

    /**
     * Creates a criteria with default pagination (offset=0, limit={@value #DEFAULT_LIMIT})
     * and no filters applied.
     *
     * @return criteria with default settings
     */
    public static EventLogSearchCriteria defaults() {
        return new EventLogSearchCriteria(
                null, null, null, null,
                null, null, null, null,
                null, null, null, null,
                null, null,
                0, DEFAULT_LIMIT, null, false
        );
    }

    /**
     * Returns a new {@link Builder} with default pagination settings.
     *
     * @return a new builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Fluent builder for constructing {@link EventLogSearchCriteria} instances.
     *
     * <p>All filter fields default to {@code null} (not applied). Pagination defaults are:
     * <ul>
     *   <li>{@code offset} = 0</li>
     *   <li>{@code limit} = {@value EventLogSearchCriteria#DEFAULT_LIMIT}</li>
     *   <li>{@code sortAscending} = {@code false} (descending)</li>
     * </ul>
     *
     * <p>The {@link #build()} method delegates to the record's canonical constructor,
     * so all compact constructor validations are applied.
     */
    public static final class Builder {

        private LocalDateTime dateTimeFrom;
        private LocalDateTime dateTimeTo;
        private Severity severity;
        private TransactionStatus transactionStatus;
        private String user;
        private String computer;
        private String application;
        private String event;
        private String comment;
        private String metadata;
        private String data;
        private Long session;
        private Long connection;
        private String server;
        private int offset;
        private int limit = DEFAULT_LIMIT;
        private SortField sortField;
        private boolean sortAscending;

        private Builder() {
        }

        public Builder dateTimeFrom(LocalDateTime dateTimeFrom) {
            this.dateTimeFrom = dateTimeFrom;
            return this;
        }

        public Builder dateTimeTo(LocalDateTime dateTimeTo) {
            this.dateTimeTo = dateTimeTo;
            return this;
        }

        public Builder severity(Severity severity) {
            this.severity = severity;
            return this;
        }

        public Builder transactionStatus(TransactionStatus transactionStatus) {
            this.transactionStatus = transactionStatus;
            return this;
        }

        public Builder user(String user) {
            this.user = user;
            return this;
        }

        public Builder computer(String computer) {
            this.computer = computer;
            return this;
        }

        public Builder application(String application) {
            this.application = application;
            return this;
        }

        public Builder event(String event) {
            this.event = event;
            return this;
        }

        public Builder comment(String comment) {
            this.comment = comment;
            return this;
        }

        public Builder metadata(String metadata) {
            this.metadata = metadata;
            return this;
        }

        public Builder data(String data) {
            this.data = data;
            return this;
        }

        public Builder session(Long session) {
            this.session = session;
            return this;
        }

        public Builder connection(Long connection) {
            this.connection = connection;
            return this;
        }

        public Builder server(String server) {
            this.server = server;
            return this;
        }

        public Builder offset(int offset) {
            this.offset = offset;
            return this;
        }

        public Builder limit(int limit) {
            this.limit = limit;
            return this;
        }

        public Builder sortField(SortField sortField) {
            this.sortField = sortField;
            return this;
        }

        public Builder sortAscending(boolean sortAscending) {
            this.sortAscending = sortAscending;
            return this;
        }

        /**
         * Builds the {@link EventLogSearchCriteria} instance.
         *
         * <p>Delegates to the record's canonical constructor, which validates
         * pagination bounds and date range consistency.
         *
         * @return a new criteria instance
         * @throws IllegalArgumentException if validation fails
         */
        public EventLogSearchCriteria build() {
            return new EventLogSearchCriteria(
                    dateTimeFrom, dateTimeTo, severity, transactionStatus,
                    user, computer, application, event,
                    comment, metadata, data, session,
                    connection, server,
                    offset, limit, sortField, sortAscending
            );
        }
    }
}
