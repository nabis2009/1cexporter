package com.onec.log.core;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;

/**
 * Configuration settings for the event log exporter.
 *
 * <p>This class defines all tunable parameters that control export behavior,
 * including batch sizes, parallelism, timeouts, and mode selection.
 *
 * <p>All setters validate their inputs and throw {@link IllegalArgumentException}
 * for invalid values.
 *
 * <p><strong>Construction:</strong> Use the no-arg constructor followed by the
 * validating {@code setXxx} setters (the path Spring Boot property binding uses).
 * The setters apply the documented field defaults and reject invalid values.
 *
 * <p><strong>Thread safety:</strong> This class is mutable and not thread-safe.
 * It is intended to be fully configured during application startup (via Spring Boot
 * property binding) and then treated as effectively immutable. Do not modify
 * settings after passing them to {@code com.onec.log.exporter.EventLogExporter}.
 *
 * @see "EventLogExporter in onec-log-exporter module"
 */
@Data
@NoArgsConstructor
public class EventLogExporterSettings {

    /**
     * Path to the 1C:Enterprise event log folder containing .lgp/.lgf files.
     */
    @Nullable
    private String logFolder;

    /**
     * Default number of events per write batch.
     */
    public static final int DEFAULT_PORTION = 1_000;

    /**
     * Number of events per write batch. Higher values improve throughput
     * but increase memory usage. Default: 1,000.
     */
    private int portion = DEFAULT_PORTION;

    /**
     * Time zone for interpreting event timestamps. Default: system default.
     */
    private ZoneId timeZone = ZoneId.systemDefault();

    /**
     * Maximum degree of parallelism for writer threads. Default: 1.
     */
    private int writingMaxDop = 1;

    /**
     * Queue capacity multiplier (capacity = portion * collectedFactor). Default: 2.
     */
    private int collectedFactor = 2;

    /**
     * Timeout in seconds for waiting for new events in live mode. Default: 5.
     */
    private int readingTimeout = 5;

    /**
     * When {@code true}, reads all historical events (archive mode).
     * When {@code false}, tails the log for new events (live mode). Default: false.
     */
    private boolean loadArchive = false;

    /**
     * How long to keep draining the old {@code .lgp} after a newer one appears, in milliseconds.
     * 1C keeps appending to a file for a short while after creating its successor; the drain waits
     * for a clean end of stream, bounded by this timeout. Default: 2000.
     */
    private long rotationDrainTimeoutMs = 2000;

    /**
     * Skip events with timestamps before this instant. Useful for partial re-export.
     */
    private Instant skipEventsBeforeDate;

    /**
     * Number of retry attempts for failed write operations.
     * Zero means no retries. Default: 3.
     */
    private int retryAttempts = 3;

    /**
     * Base delay in milliseconds between retry attempts.
     * Used with exponential backoff strategy. Default: 1000.
     */
    private long retryBaseDelayMs = 1000;

    /**
     * Graceful shutdown timeout in seconds. The exporter waits this long
     * for the queue to drain before forcing shutdown. Default: 30.
     */
    private int shutdownGracefulTimeoutSec = 30;

    /**
     * Forced shutdown timeout in seconds. After graceful timeout expires,
     * the exporter waits this long for threads to terminate. Default: 5.
     */
    private int shutdownForceTimeoutSec = 5;

    /**
     * Pause duration in milliseconds when no events are available.
     * Must be >= 20 to prevent busy-waiting. Default: 500.
     */
    private long idlePauseMs = 500;

    /**
     * Default maximum entries in each {@code .lgf} reference cache ({@code objects} and {@code referencedObjects}).
     */
    public static final int DEFAULT_LGF_CACHE_MAX_SIZE = 10_000;

    /**
     * Default TTL in seconds for cached {@code .lgf} references (1 hour).
     */
    public static final long DEFAULT_LGF_CACHE_TTL_SEC = 3_600;

    /**
     * Timeout in seconds for resolving event log references (users, computers, metadata).
     * Must be positive. Default: 5.
     */
    private long referenceResolutionTimeoutSec = 5;

    /**
     * Maximum number of entries in each {@code .lgf} reference cache ({@code objects} and
     * {@code referencedObjects}). Must be positive. Default: 10,000.
     */
    private int lgfCacheMaxSize = DEFAULT_LGF_CACHE_MAX_SIZE;

    /**
     * Time-to-live in seconds for cached {@code .lgf} references (expire-after-write).
     * Must be positive. Default: 3,600 (1 hour).
     */
    private long lgfCacheTtlSec = DEFAULT_LGF_CACHE_TTL_SEC;

    /**
     * Maximum time (ms) a path may continuously hold a work-admission slot before voluntarily
     * yielding it (release + re-acquire) so waiting paths get a turn under sustained backlog.
     * {@code 0} disables the periodic yield (a busy path keeps its slot until it goes idle).
     * Default: 30000.
     */
    private long busyLeaseMs = 30_000;

    /**
     * Event positions the orchestrator has classified as poison (reference resolution
     * repeatedly timed out); the converter skips them instead of retrying forever.
     * Defaults to {@link PoisonPositions#NONE} for CLI/tests/standalone use.
     */
    private PoisonPositions poisonPositions = PoisonPositions.NONE;

    /** Never null: a null argument resets to {@link PoisonPositions#NONE}. */
    public void setPoisonPositions(@Nullable PoisonPositions poisonPositions) {
        this.poisonPositions = poisonPositions != null ? poisonPositions : PoisonPositions.NONE;
    }

    public void setPortion(int portion) {
        if (portion <= 0) {
            throw new IllegalArgumentException("Portion must be > 0, got: " + portion);
        }
        this.portion = portion;
    }

    public void setWritingMaxDop(int writingMaxDop) {
        if (writingMaxDop <= 0) {
            throw new IllegalArgumentException("WritingMaxDop must be > 0, got: " + writingMaxDop);
        }
        this.writingMaxDop = writingMaxDop;
    }

    public void setCollectedFactor(int collectedFactor) {
        if (collectedFactor <= 0) {
            throw new IllegalArgumentException("CollectedFactor must be > 0, got: " + collectedFactor);
        }
        this.collectedFactor = collectedFactor;
    }

    public void setReadingTimeout(int readingTimeout) {
        if (readingTimeout <= 0) {
            throw new IllegalArgumentException("ReadingTimeout must be > 0, got: " + readingTimeout);
        }
        this.readingTimeout = readingTimeout;
    }

    public void setRotationDrainTimeoutMs(long rotationDrainTimeoutMs) {
        if (rotationDrainTimeoutMs <= 0) {
            throw new IllegalArgumentException(
                    "RotationDrainTimeoutMs must be > 0, got: " + rotationDrainTimeoutMs);
        }
        this.rotationDrainTimeoutMs = rotationDrainTimeoutMs;
    }

    public void setRetryAttempts(int retryAttempts) {
        if (retryAttempts < 0) {
            throw new IllegalArgumentException("RetryAttempts must be >= 0, got: " + retryAttempts);
        }
        this.retryAttempts = retryAttempts;
    }

    public void setRetryBaseDelayMs(long retryBaseDelayMs) {
        if (retryBaseDelayMs < 0) {
            throw new IllegalArgumentException("RetryBaseDelayMs must be >= 0, got: " + retryBaseDelayMs);
        }
        this.retryBaseDelayMs = retryBaseDelayMs;
    }

    public void setShutdownGracefulTimeoutSec(int shutdownGracefulTimeoutSec) {
        if (shutdownGracefulTimeoutSec < 0) {
            throw new IllegalArgumentException("ShutdownGracefulTimeoutSec must be >= 0, got: " + shutdownGracefulTimeoutSec);
        }
        this.shutdownGracefulTimeoutSec = shutdownGracefulTimeoutSec;
    }

    public void setShutdownForceTimeoutSec(int shutdownForceTimeoutSec) {
        if (shutdownForceTimeoutSec < 0) {
            throw new IllegalArgumentException("ShutdownForceTimeoutSec must be >= 0, got: " + shutdownForceTimeoutSec);
        }
        this.shutdownForceTimeoutSec = shutdownForceTimeoutSec;
    }

    public void setIdlePauseMs(long idlePauseMs) {
        if (idlePauseMs < 20) {
            throw new IllegalArgumentException("IdlePauseMs must be >= 20, got: " + idlePauseMs);
        }
        this.idlePauseMs = idlePauseMs;
    }

    public void setReferenceResolutionTimeoutSec(long referenceResolutionTimeoutSec) {
        if (referenceResolutionTimeoutSec <= 0) {
            throw new IllegalArgumentException("ReferenceResolutionTimeoutSec must be > 0, got: " + referenceResolutionTimeoutSec);
        }
        this.referenceResolutionTimeoutSec = referenceResolutionTimeoutSec;
    }

    public void setLgfCacheMaxSize(int lgfCacheMaxSize) {
        if (lgfCacheMaxSize <= 0) {
            throw new IllegalArgumentException("LgfCacheMaxSize must be > 0, got: " + lgfCacheMaxSize);
        }
        this.lgfCacheMaxSize = lgfCacheMaxSize;
    }

    public void setLgfCacheTtlSec(long lgfCacheTtlSec) {
        if (lgfCacheTtlSec <= 0) {
            throw new IllegalArgumentException("LgfCacheTtlSec must be > 0, got: " + lgfCacheTtlSec);
        }
        this.lgfCacheTtlSec = lgfCacheTtlSec;
    }

    public void setTimeZone(ZoneId timeZone) {
        Objects.requireNonNull(timeZone, "timeZone must not be null");
        this.timeZone = timeZone;
    }

    /**
     * @param skipEventsBeforeDate may be null to disable date filtering
     */
    public void setSkipEventsBeforeDate(@Nullable Instant skipEventsBeforeDate) {
        this.skipEventsBeforeDate = skipEventsBeforeDate;
    }
}

