package com.onec.log.core.query;

/**
 * Enumeration of allowed sort fields for event log search queries.
 *
 * <p>Only fields commonly used for sorting in analytical queries are included.
 * Fields like {@code comment} or {@code data} are excluded because sorting
 * by large text columns is rarely useful and expensive in analytical databases.
 *
 * <p>Restricts sort field values to a known safe set, preventing injection
 * of arbitrary field names into storage queries (ClickHouse SQL, Elasticsearch DSL, etc.).
 *
 * @see EventLogSearchCriteria#sortField()
 */
public enum SortField {

    DATE_TIME,
    SEVERITY,
    USER,
    COMPUTER,
    APPLICATION,
    EVENT,
    SESSION,
    METADATA,
    CONNECTION,
    SERVER
}
