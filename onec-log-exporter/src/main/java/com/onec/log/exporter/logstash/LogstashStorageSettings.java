package com.onec.log.exporter.logstash;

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
 * Configuration settings for Logstash TCP input storage.
 *
 * <p>Includes connection details, index naming, retry behavior,
 * batch timeout, socket buffer configuration, and cursor index configuration.
 */
@Getter
@Setter
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class LogstashStorageSettings extends AbstractStorageSettings {

    public static final int DEFAULT_MAXIMUM_RETRIES = AbstractStorageSettings.DEFAULT_MAXIMUM_RETRIES;
    public static final int DEFAULT_MAX_RETRY_TIMEOUT_SEC = AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC;
    public static final int DEFAULT_BATCH_TIMEOUT_SEC = 60;
    public static final int DEFAULT_SOCKET_BUFFER_SIZE = 65536;

    private List<LogstashNode> nodes = new ArrayList<>();

    private String index = "";

    /**
     * Index separation strategy:
     * <ul>
     *   <li>"H" - hourly indices (yyyyMMddHH)</li>
     *   <li>"D" - daily indices (yyyyMMdd)</li>
     *   <li>"M" - monthly indices (yyyyMM)</li>
     *   <li>empty or other - single index with "-all" suffix</li>
     * </ul>
     */
    private String separation = "";

    /**
     * Timeout for batch write operations.
     * Defaults to 60 seconds.
     */
    private Duration batchTimeout = Duration.ofSeconds(DEFAULT_BATCH_TIMEOUT_SEC);

    /**
     * Custom cursor index name for storing position.
     * If empty or blank, defaults to ".event-log-cursors" at runtime.
     * The value is sanitized (lowercased, invalid characters removed) before use.
     * Useful for test isolation when multiple storages share the same Logstash instance.
     */
    private String cursorIndex = "";

    private int cursorRetryAttempts = 2;
    private long cursorRetryDelayMs = 500;

    /**
     * TCP socket send buffer size in bytes.
     * Defaults to 65536.
     */
    private int socketBufferSize = DEFAULT_SOCKET_BUFFER_SIZE;

    /**
     * Whether TCP keep-alive is enabled for Logstash connections.
     * Defaults to true.
     */
    private boolean keepAliveEnabled = true;

}
