package com.onec.log.exporter.loki;

import com.onec.log.exporter.auth.AbstractStorageSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Configuration settings for Loki Push API storage.
 *
 * <p>Includes connection details, label naming, retry behavior,
 * batch timeout, payload compression, and cursor file configuration.
 */
@Getter
@Setter
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class LokiStorageSettings extends AbstractStorageSettings {

    public static final int DEFAULT_BATCH_TIMEOUT_SEC = 60;

    private List<LokiNode> nodes = new ArrayList<>();

    /**
     * Database name used as Loki label ({@code job="<databaseName>"}).
     */
    private String databaseName = "";

    /**
     * Global tenant ID for multi-tenant Loki (X-Scope-OrgID header).
     * Node-level tenantId takes priority over this setting.
     */
    private String tenantId = "";

    /**
     * Compression algorithm for push request body.
     * <p>For JSON format: "gzip" or "none" (Snappy block is not compatible with Loki JSON API).
     * <p>For Protobuf format: Snappy block compression is always used (this field is ignored).
     * <p>Defaults to "gzip".
     */
    private CompressionType compressionType = CompressionType.GZIP;

    /**
     * Serialization format for push request body.
     * Protobuf + Snappy is significantly faster than JSON + GZIP.
     */
    private PayloadFormat payloadFormat = PayloadFormat.JSON;

    /**
     * Stream separation strategy used for cursor file naming:
     * <ul>
     *   <li>"H" - hourly separation (yyyyMMddHH suffix)</li>
     *   <li>"D" - daily separation (yyyyMMdd suffix)</li>
     *   <li>"M" - monthly separation (yyyyMM suffix)</li>
     *   <li>empty or other - single stream with "-all" suffix</li>
     * </ul>
     */
    private String separation = "";

    /**
     * Timeout for batch write operations.
     * Defaults to 60 seconds.
     */
    private Duration batchTimeout = Duration.ofSeconds(DEFAULT_BATCH_TIMEOUT_SEC);

    /**
     * Path to cursor file for storing export position.
     * Used for crash recovery since Loki does not support key-value cursor storage.
     */
    private String cursorFilePath = "";

    private int cursorRetryAttempts = 2;
    private long cursorRetryDelayMs = 500;
}
