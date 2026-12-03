package com.onec.log.manager;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import lombok.Data;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Data
public class Configuration {
    @SuppressWarnings("java:S1075") // Default value for a configurable field
    static final String DEFAULT_LOG_PATH = "/var/log/1cexporter";

    private boolean enabled = false;
    private List<ClstFolder> clstFolders = new ArrayList<>();
    private StorageType storageType = StorageType.NONE;
    private int portion = 1000;
    private int writingMaxDop = 1;
    private int collectedFactor = 2;
    private boolean loadArchive = false;
    private int readingTimeout = 5;
    private long rotationDrainTimeoutMs = 2000;
    private Instant skipEventsBeforeDate = Instant.EPOCH;
    private String timeZone = "";
    private String clickHouseConnectionString = "";
    private List<ElasticSearchNode> elasticSearchNodes = new ArrayList<>();
    private String elasticSearchSeparation = "H";
    private int elasticSearchMaximumRetries = 3;
    private int elasticSearchMaxRetryTimeoutSec = 30;
    private int maxConcurrentExporters = 3;
    private int shutdownGracefulTimeoutSec = 30;
    private int shutdownForceTimeoutSec = 5;
    private int restartDelaySec = 5;
    private int maxRestartDelaySec = 300;
    private int retryAttempts = 3;
    private long retryBaseDelayMs = 1000;
    private long idlePauseMs = 500;
    private long referenceResolutionTimeoutSec = 5;
    private int lgfCacheMaxSize = EventLogExporterSettings.DEFAULT_LGF_CACHE_MAX_SIZE;
    private long lgfCacheTtlSec = EventLogExporterSettings.DEFAULT_LGF_CACHE_TTL_SEC;
    private long busyLeaseMs = 30_000;
    private String logPath = DEFAULT_LOG_PATH;
    private int logRetentionDays = 30;
    private int logMaxFileSizeMb = 100;
    private boolean logFileEnabled = false;

    private static String maskSensitive(String value) {
        return value != null && !value.isEmpty() ? "[PROTECTED]" : "''";
    }

    @Override
    public String toString() {
        return "Configuration(" +
                "enabled=" + enabled +
                ", clstFolders=" + clstFolders +
                ", storageType=" + storageType +
                ", portion=" + portion +
                ", writingMaxDop=" + writingMaxDop +
                ", collectedFactor=" + collectedFactor +
                ", loadArchive=" + loadArchive +
                ", readingTimeout=" + readingTimeout +
                ", rotationDrainTimeoutMs=" + rotationDrainTimeoutMs +
                ", skipEventsBeforeDate=" + skipEventsBeforeDate +
                ", timeZone='" + timeZone + '\'' +
                ", clickHouseConnectionString=" + maskSensitive(clickHouseConnectionString) +
                ", elasticSearchNodes=" + (!elasticSearchNodes.isEmpty()
                        ? "[" + elasticSearchNodes.size() + " node(s), PROTECTED]" : "[]") +
                ", elasticSearchSeparation='" + elasticSearchSeparation + '\'' +
                ", elasticSearchMaximumRetries=" + elasticSearchMaximumRetries +
                ", elasticSearchMaxRetryTimeoutSec=" + elasticSearchMaxRetryTimeoutSec +
                ", maxConcurrentExporters=" + maxConcurrentExporters +
                ", shutdownGracefulTimeoutSec=" + shutdownGracefulTimeoutSec +
                ", shutdownForceTimeoutSec=" + shutdownForceTimeoutSec +
                ", restartDelaySec=" + restartDelaySec +
                ", maxRestartDelaySec=" + maxRestartDelaySec +
                ", retryAttempts=" + retryAttempts +
                ", retryBaseDelayMs=" + retryBaseDelayMs +
                ", idlePauseMs=" + idlePauseMs +
                ", referenceResolutionTimeoutSec=" + referenceResolutionTimeoutSec +
                ", lgfCacheMaxSize=" + lgfCacheMaxSize +
                ", lgfCacheTtlSec=" + lgfCacheTtlSec +
                ", logPath='" + logPath + '\'' +
                ", logRetentionDays=" + logRetentionDays +
                ", logMaxFileSizeMb=" + logMaxFileSizeMb +
                ", logFileEnabled=" + logFileEnabled +
                ")";
    }
}
