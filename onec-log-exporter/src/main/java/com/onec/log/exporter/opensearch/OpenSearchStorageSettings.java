package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AbstractStorageSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.util.ArrayList;
import java.util.List;

/**
 * Configuration settings for OpenSearch storage.
 *
 * <p>Includes connection details, index naming, retry behavior,
 * and index rotation (separation) strategy.
 */
@Getter
@Setter
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class OpenSearchStorageSettings extends AbstractStorageSettings {

    private List<OpenSearchNode> nodes = new ArrayList<>();

    private String index = "";

    /**
     * Index separation strategy:
     * <ul>
     *   <li>"H" - hourly indices ({@code yyyyMMddHH})</li>
     *   <li>"D" - daily indices ({@code yyyyMMdd})</li>
     *   <li>"M" - monthly indices ({@code yyyyMM})</li>
     *   <li>empty or other - single index with {@code -all} suffix</li>
     * </ul>
     *
     * <p><strong>Performance warning:</strong> for archival 1C event logs prefer the empty
     * default ({@code -all}) or {@code "M"}. Setting {@code "H"} on archival workloads
     * produces hundreds of tiny indices (one per hour, each with its own primary and replica
     * shards), causing shard explosion, inflated cluster state, slower search and significant
     * write amplification. Hourly separation is only justified for high-volume real-time
     * ingestion with TTL-based retention and horizontal scale-out.
     */
    private String separation = "";

    /**
     * Custom cursor index name for storing position.
     * If empty or blank, defaults to ".event-log-cursors" at runtime.
     * The value is sanitized (lowercased, invalid characters removed) before use.
     * Useful for test isolation when multiple storages share the same OpenSearch instance.
     */
    private String cursorIndex = "";

    /**
     * Whether to use a deterministic document {@code _id} derived from
     * {@code (fileName, endPosition)} for exactly-once dedup on retry.
     *
     * <p>Default {@code false}: OpenSearch auto-generates the {@code _id}, which avoids
     * the per-document version lookup overhead and noticeably increases bulk ingest
     * throughput. The trade-off is that retried batches can produce duplicates;
     * cursor-based at-least-once delivery still applies, so duplicates only occur for
     * the in-flight batch on which the retry was triggered.
     *
     * <p>When {@code true}, document IDs are derived from the source file name and byte
     * position, providing exactly-once semantics on retry at the cost of a version
     * conflict check on every indexed document.
     */
    private boolean deterministicIds = false;

    /**
     * Refresh interval applied to the index template (and therefore to newly created indices
     * matching the template). Format follows OpenSearch time units: {@code 30s}, {@code 1m},
     * {@code -1} to disable. The default {@code 30s} batches refresh cycles to drastically reduce
     * indexing overhead on bulk ingest workloads — the dominant contributor to throughput on
     * archival 1C exports. Lower values trade throughput for fresher search visibility.
     *
     * <p>Note: changing this value affects only newly created indices. Existing indices must be
     * updated explicitly via {@code PUT /<index>/_settings { "index.refresh_interval": "..." }}.
     */
    private String refreshInterval = "30s";
}
