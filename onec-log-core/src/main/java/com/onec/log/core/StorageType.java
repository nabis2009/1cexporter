package com.onec.log.core;

import java.util.Locale;

/**
 * Supported storage backend types for event log export.
 *
 * <p>Each storage type corresponds to a specific {@link EventLogWriter} implementation.
 */
public enum StorageType {

    /**
     * Placeholder for pending storage type resolution during exporter initialization.
     *
     * <p><strong>Internal use only.</strong> Used by ExportersManager to create
     * an initial ExportContext before the actual storage type is determined.
     * Must not appear in configuration or API responses.
     */
    PENDING,

    /**
     * No storage configured (disabled).
     */
    NONE,

    /**
     * ClickHouse columnar database storage.
     */
    CLICKHOUSE,

    /**
     * Elasticsearch search and analytics engine storage.
     */
    ELASTICSEARCH,

    /**
     * OpenSearch search and analytics engine storage.
     */
    OPENSEARCH,

    /**
     * Logstash data processing pipeline.
     */
    LOGSTASH,

    /**
     * Grafana Loki log aggregation system.
     */
    LOKI,

    /**
     * Grafana Alloy OpenTelemetry Collector (OTLP HTTP).
     */
    ALLOY,

    /**
     * VictoriaLogs log aggregation system.
     */
    VICTORIALOGS,

    /**
     * Local file storage (JSON/CSV/LOG format).
     */
    FILE;

    /**
     * Converts a string to a {@link StorageType} enum constant.
     *
     * @param name the storage type name (case-insensitive)
     * @return the corresponding StorageType
     * @throws IllegalArgumentException if the name is not recognized
     */
    public static StorageType fromString(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("Storage type name must not be null or empty");
        }
        try {
            return StorageType.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown storage type: " + name, e);
        }
    }
}

