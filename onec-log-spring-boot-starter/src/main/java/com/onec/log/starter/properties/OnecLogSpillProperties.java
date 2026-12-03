package com.onec.log.starter.properties;

import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Disk spill buffer configuration for graceful degradation when storage is unavailable.
 *
 * <p>When enabled, events that cannot be written to the primary storage (due to
 * circuit breaker open or retry exhaustion) are buffered to disk and replayed
 * when the storage recovers.
 */
@Getter
@Setter
@ToString
public class OnecLogSpillProperties {

    private static final String DEFAULT_SPILL_DIR = "1cexporter-spill";

    /**
     * Whether to enable the disk spill buffer for graceful degradation.
     *
     * <p>Enabled by default: on a primary-storage outage, batches are buffered to disk and replayed
     * when storage recovers, and the cursor is held back until they are durably handled
     * (see {@code docs/design/spill-rpo.md}). Applies to all remote backends (ClickHouse, Loki, Alloy,
     * VictoriaLogs, Logstash, Elasticsearch, OpenSearch). It is automatically skipped for file storage,
     * which shares the same local disk as the spill buffer and therefore gains nothing from it.
     *
     * <p>For durability across restarts, configure {@link #directory} to a persistent path — when unset,
     * the system temp directory is used (and a warning is logged), where spill data may be lost on restart.
     */
    private boolean enabled = true;

    /**
     * Directory for storing spill files.
     * If not specified, defaults to system temp directory with a "1cexporter-spill" subdirectory.
     */
    private String directory;

    /**
     * Maximum total size of spill files in megabytes.
     */
    @Min(value = 1, message = "maxSizeMb must be at least 1")
    private long maxSizeMb = 1024;

    /**
     * Interval in seconds between replay attempts.
     */
    @Min(value = 1, message = "replayIntervalSeconds must be at least 1")
    private long replayIntervalSeconds = 30;

    /**
     * TTL for spill files in hours. Files older than this are deleted during cleanup.
     * Set to 0 to disable TTL-based cleanup.
     */
    @Min(value = 0, message = "ttlHours must be non-negative (0 = disabled)")
    private long ttlHours = 72;

    /**
     * Whether to evict oldest spill files when total size exceeds maxSizeMb.
     */
    private boolean evictionEnabled = true;

    /**
     * Counted replay failures after which a spill file is moved to the buffer's quarantine.
     *
     * <p>A failure counts only if the storage accepted other events since the file's previous
     * failure: the storage keeps rejecting this batch while taking others, so the batch itself is
     * most likely what it refuses. An {@link Error} reported by replay is never counted (ADR-0014).
     * A quarantined file is no longer replayed and releases the cursor;
     * it stays on disk until {@link #ttlHours} and can be moved back into the buffer by hand.
     * {@code 0} disables quarantine: such a batch holds the cursor until TTL. See ADR-0008.
     */
    @Min(value = 0, message = "quarantineAfterFailures must be non-negative (0 = disabled)")
    private int quarantineAfterFailures = 3;

    /**
     * How long {@code close()} may keep the spill buffer open for writes already handed to the primary
     * storage. Milliseconds; {@code 0} disables the wait.
     *
     * <p>A write abandoned at the forced-shutdown deadline settles whenever the backend finally answers,
     * which may be after the exporter has closed. Until the buffer is armed, such a batch can still be
     * spilled and replayed on the next start; afterwards it is counted in {@code onec.log.events.lost}.
     *
     * <p>This value is an upper bound, not an allowance. The actual ceiling is whatever is left of
     * {@code onec.log.shutdown.graceful-timeout-sec + force-timeout-sec} when the drain begins, because
     * the drain spends the exporter's close budget rather than adding to it. When a slow
     * {@code SpillReplayService.close()} has already spent that budget, the drain is skipped entirely.
     */
    @Min(value = 0, message = "closeDrainTimeoutMs must be non-negative (0 = disabled)")
    private long closeDrainTimeoutMs = 2000;

    /**
     * Resolves the effective base directory for spill files.
     *
     * @param configuredDir the user-supplied value (may be blank/null)
     * @return the resolved {@link Path}, falling back to {@code java.io.tmpdir/1cexporter-spill}
     */
    public static Path resolveBaseDirectory(String configuredDir) {
        if (configuredDir != null && !configuredDir.isBlank()) {
            return Paths.get(configuredDir);
        }
        return Paths.get(System.getProperty("java.io.tmpdir"), DEFAULT_SPILL_DIR);
    }
}
