package com.onec.log.manager;

/**
 * Configuration record for dynamically-configured storage backends.
 *
 * <p>Represents a storage configuration created via the UI (StorageService)
 * rather than via application properties. Used by {@code DynamicStorageFactory}
 * to create the appropriate {@link com.onec.log.core.EventLogWriter}.
 *
 * @param type            storage type (clickhouse, elasticsearch, opensearch, logstash, loki, alloy, victorialogs, file)
 * @param url             connection URL
 * @param username        authentication username
 * @param password        authentication password
 * @param separation      index rotation strategy (H/D/M)
 * @param bearerToken     bearer token for authentication
 * @param tenantId        tenant ID for multi-tenancy (Loki, VictoriaLogs)
 * @param gzipEnabled     whether GZIP compression is enabled
 * @param protobufEnabled whether Protobuf payload format is enabled (Loki only)
 * @param sslInsecure        whether to skip SSL certificate verification
 * @param truststorePath     path to SSL truststore file (JKS, PKCS12, PEM)
 * @param truststorePassword truststore password
 * @param apiKey             API key for authentication
 * @param accountId          account ID for multi-tenancy (VictoriaLogs)
 * @param projectId          project ID for multi-tenancy (VictoriaLogs)
 * @param outputDirectory    output directory for file storage
 * @param fileFormat         file format for file storage (json, csv, log)
 * @param maxFileSizeMb      maximum file size in MB for file storage
 * @param rotationEnabled    whether file rotation is enabled
 * @param deterministicIds   whether to use deterministic document {@code _id} derived from
 *                           {@code (fileName, endPosition)} for exactly-once dedup on retry
 *                           (Elasticsearch / OpenSearch only); {@code null} or {@code false}
 *                           lets the backend auto-generate the {@code _id} for higher throughput
 * @param refreshInterval    refresh interval applied to the index template for newly created
 *                           indices (Elasticsearch / OpenSearch only); accepts ES/OS time units
 *                           ({@code 30s}, {@code 1m}) or {@code -1} to disable; {@code null}
 *                           falls back to the storage default ({@code 30s})
 */
public record DynamicStorageConfig(
        String type,
        String url,
        String username,
        String password,
        String separation,
        String bearerToken,
        String tenantId,
        Boolean gzipEnabled,
        Boolean protobufEnabled,
        Boolean sslInsecure,
        String truststorePath,
        String truststorePassword,
        String apiKey,
        String accountId,
        String projectId,
        String outputDirectory,
        String fileFormat,
        Long maxFileSizeMb,
        Boolean rotationEnabled,
        Boolean deterministicIds,
        String refreshInterval
) {}
