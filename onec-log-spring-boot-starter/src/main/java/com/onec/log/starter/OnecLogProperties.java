package com.onec.log.starter;

import com.onec.log.manager.ClstFolder;
import com.onec.log.starter.properties.OnecLogAlloyProperties;
import com.onec.log.starter.properties.OnecLogClickHouseProperties;
import com.onec.log.starter.properties.OnecLogConverterProperties;
import com.onec.log.starter.properties.OnecLogElasticSearchProperties;
import com.onec.log.starter.properties.OnecLogExporterProperties;
import com.onec.log.starter.properties.OnecLogFileProperties;
import com.onec.log.starter.properties.OnecLogLogstashProperties;
import com.onec.log.starter.properties.OnecLogLokiProperties;
import com.onec.log.starter.properties.OnecLogMetricsProperties;
import com.onec.log.starter.properties.OnecLogOpenSearchProperties;
import com.onec.log.starter.properties.OnecLogParserProperties;
import com.onec.log.starter.properties.OnecLogQueryProperties;
import com.onec.log.starter.properties.OnecLogServerProperties;
import com.onec.log.starter.properties.OnecLogShutdownProperties;
import com.onec.log.starter.properties.OnecLogSpillProperties;
import com.onec.log.starter.properties.OnecLogVictoriaLogsProperties;
import com.onec.log.starter.validation.ValidTimeZone;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Configuration properties for 1C Log Exporter.
 * <p>
 * All password fields are protected from exposure via:
 * - {@code @ToString.Exclude} - excludes from toString() output
 * - {@code @JsonProperty(WRITE_ONLY)} - excludes from JSON serialization
 * <p>
 * List fields are returned as unmodifiable copies for thread safety.
 *
 * <p>Since 2.4.0 the per-domain configuration classes have been extracted to
 * the {@code com.onec.log.starter.properties} package (see {@code OnecLog*Properties}).
 */
@Getter
@Setter
@ToString
@Validated
@ConfigurationProperties(prefix = "onec.log")
public class OnecLogProperties {

    /**
     * Whether to enable the 1C Log Exporter auto-configuration.
     */
    private boolean enabled = true;

    /**
     * List of 1C cluster folders to monitor for event logs.
     */
    @Getter(AccessLevel.NONE)
    private List<ClstFolder> clstFolders = new ArrayList<>();

    /**
     * Number of events to process in a single batch.
     */
    @Min(value = 1, message = "portion must be at least 1")
    @Max(value = 100_000, message = "portion must not exceed 100000")
    private int portion = 1000;

    /**
     * Maximum degree of parallelism for write operations.
     */
    @Min(value = 1, message = "writingMaxDop must be at least 1")
    private int writingMaxDop = 1;

    /**
     * Queue capacity multiplier relative to portion size.
     */
    @Min(value = 1, message = "collectedFactor must be at least 1 to avoid division by zero")
    private int collectedFactor = 2;

    /**
     * Whether to load archived (historical) logs or only tail new events.
     */
    private boolean loadArchive = false;

    /**
     * Timeout in seconds when waiting for new events.
     */
    @Min(value = 1, message = "readingTimeout must be at least 1")
    private int readingTimeout = 5;

    /**
     * How long (in milliseconds) to keep draining the old {@code .lgp} after a newer one appears.
     *
     * <p>1C keeps appending to a file for a short while after creating its successor; switching on
     * the first quiet moment would lose that tail permanently. The drain waits for a clean end of
     * stream, bounded by this timeout so a file that never stops growing cannot stall the rotation.
     * Expiry is reported with a WARN and the {@code onec.log.reader.rotation.forced} counter.
     */
    @Min(value = 1, message = "rotationDrainTimeoutMs must be at least 1")
    private long rotationDrainTimeoutMs = 2000;

    /**
     * Time zone for event timestamp conversion.
     * When empty or null, the system default time zone is used.
     */
    @ValidTimeZone
    private String timeZone = "";

    /**
     * Events before this date will be skipped during export.
     */
    @NotNull(message = "skipEventsBeforeDate must not be null")
    private Instant skipEventsBeforeDate = Instant.EPOCH;

    @Valid
    @NotNull
    private OnecLogClickHouseProperties clickhouse = new OnecLogClickHouseProperties();

    @Valid
    @NotNull
    private OnecLogElasticSearchProperties elasticsearch = new OnecLogElasticSearchProperties();

    @Valid
    @NotNull
    private OnecLogOpenSearchProperties opensearch = new OnecLogOpenSearchProperties();

    @Valid
    @NotNull
    private OnecLogLogstashProperties logstash = new OnecLogLogstashProperties();

    @Valid
    @NotNull
    private OnecLogLokiProperties loki = new OnecLogLokiProperties();

    @Valid
    @NotNull
    private OnecLogAlloyProperties alloy = new OnecLogAlloyProperties();

    @Valid
    @NotNull
    private OnecLogVictoriaLogsProperties victorialogs = new OnecLogVictoriaLogsProperties();

    @Valid
    @NotNull
    private OnecLogFileProperties file = new OnecLogFileProperties();

    @Valid
    @NotNull
    private OnecLogQueryProperties query = new OnecLogQueryProperties();

    @Valid
    @NotNull
    private OnecLogSpillProperties spill = new OnecLogSpillProperties();

    @Valid
    @NotNull
    private OnecLogShutdownProperties shutdown = new OnecLogShutdownProperties();

    @Valid
    @NotNull
    private OnecLogExporterProperties exporter = new OnecLogExporterProperties();

    @Valid
    @NotNull
    private OnecLogConverterProperties converter = new OnecLogConverterProperties();

    @Valid
    @NotNull
    private OnecLogParserProperties parser = new OnecLogParserProperties();

    @Valid
    @NotNull
    private OnecLogServerProperties server = new OnecLogServerProperties();

    @Valid
    @NotNull
    private OnecLogMetricsProperties metrics = new OnecLogMetricsProperties();

    /**
     * Convenience accessor for metrics cardinality limit.
     *
     * @return configured max number of tracked exporter names, or null for default
     */
    public Integer getMetricsMaxTrackedExporters() {
        return metrics != null ? metrics.getMaxTrackedExporters() : null;
    }

    /**
     * Returns an unmodifiable copy of clstFolders for thread safety.
     *
     * @return unmodifiable list of cluster folders, never null
     */
    public List<ClstFolder> getClstFolders() {
        List<ClstFolder> folders = this.clstFolders;
        if (folders == null) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(folders));
    }
}
