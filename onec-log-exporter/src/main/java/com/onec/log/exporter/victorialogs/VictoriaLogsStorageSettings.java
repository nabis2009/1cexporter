package com.onec.log.exporter.victorialogs;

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
 * Configuration settings for VictoriaLogs storage.
 *
 * <p>Includes connection details, multi-tenancy, retry behavior,
 * batch timeout, GZIP compression, field mapping, and cursor file configuration.
 */
@Getter
@Setter
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class VictoriaLogsStorageSettings extends AbstractStorageSettings {

    public static final int DEFAULT_BATCH_TIMEOUT_SEC = 60;

    private List<VictoriaLogsNode> nodes = new ArrayList<>();

    /**
     * Database name used as a field in JSON payload.
     */
    private String databaseName = "";

    /**
     * Global AccountID for multi-tenant VictoriaLogs (AccountID header).
     * Node-level accountId takes priority over this setting.
     */
    private String accountId = "";

    /**
     * Global ProjectID for multi-tenant VictoriaLogs (ProjectID header).
     * Node-level projectId takes priority over this setting.
     */
    private String projectId = "";

    /**
     * Whether to enable GZIP compression for request body.
     */
    private boolean gzipEnabled = true;

    /**
     * Timeout for batch write operations.
     * Defaults to 60 seconds.
     */
    private Duration batchTimeout = Duration.ofSeconds(DEFAULT_BATCH_TIMEOUT_SEC);

    /**
     * Path to cursor file for storing export position.
     * Used for crash recovery since VictoriaLogs does not support key-value cursor storage.
     */
    private String cursorFilePath = "";

    private int cursorRetryAttempts = 2;
    private long cursorRetryDelayMs = 500;

    /**
     * Field name for the message field in VictoriaLogs.
     * Sent as {@code _msg_field} query parameter.
     */
    private String msgField = "";

    /**
     * Field name for the timestamp field in VictoriaLogs.
     * Sent as {@code _time_field} query parameter.
     */
    private String timeField = "";

    /**
     * Comma-separated list of stream field names in VictoriaLogs.
     * Sent as {@code _stream_fields} query parameter.
     */
    private String streamFields = "";
}
