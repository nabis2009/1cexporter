package com.onec.log.server.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.Map;

@Data
public class ConfigDto {
    private Boolean enabled;

    private String logFolder;

    @Min(value = 1, message = "Portion must be at least 1")
    @Max(value = 1_000_000, message = "Portion must not exceed 1000000")
    private int portion;

    @Min(value = 1, message = "Writing max DOP must be at least 1")
    @Max(value = 64, message = "Writing max DOP must not exceed 64")
    private int writingMaxDop;

    @Min(value = 1, message = "Collected factor must be at least 1")
    @Max(value = 100, message = "Collected factor must not exceed 100")
    private int collectedFactor;

    private String timeZone;

    @Min(value = 1, message = "Reading timeout must be at least 1")
    @Max(value = 3600, message = "Reading timeout must not exceed 3600")
    private int readingTimeout;

    private Boolean loadArchive = false;

    @Min(value = 1, message = "Max concurrent exporters must be at least 1")
    @Max(value = 1000, message = "Max concurrent exporters must not exceed 1000")
    private int maxConcurrentExporters;

    @Min(value = 20, message = "Idle pause must be at least 20 ms")
    @Max(value = 60000, message = "Idle pause must not exceed 60000 ms")
    private long idlePauseMs;

    private String logPath;

    @Min(value = 1, message = "Log retention must be at least 1 day")
    @Max(value = 365, message = "Log retention must not exceed 365 days")
    private int logRetentionDays;

    @Min(value = 1, message = "Log max file size must be at least 1 MB")
    @Max(value = 10240, message = "Log max file size must not exceed 10240 MB")
    private int logMaxFileSizeMb = 100;

    private Boolean logFileEnabled = false;

    @Size(max = 10, message = "Too many log level entries")
    private Map<String, String> logLevels;

    private String spillDirectory;

    @Min(value = 0, message = "Spill max size must not be negative")
    @Max(value = 102400, message = "Spill max size must not exceed 102400 MB")
    private long spillMaxSizeMb;

    private long spillReplayIntervalSeconds;

    private long spillPendingFiles;
    private long spillPendingSizeBytes;
}
