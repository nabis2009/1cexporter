package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.StorageDestinationResolver;
import com.onec.log.exporter.file.FileStorage;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerAware;
import com.onec.log.exporter.composite.CompositeEventLogWriter;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.CloseBudget;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.manager.StorageFactory;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import com.onec.log.starter.properties.OnecLogSpillProperties;

/**
 * Decorator over {@link StorageFactory} that wraps created writers with
 * {@link FallbackEventLogWriter} for graceful degradation via disk spill.
 *
 * <p>When spill is enabled, each writer created by the delegate factory is wrapped
 * with a fallback writer that spills events to disk when the primary storage is unavailable.
 *
 * @see FallbackEventLogWriter
 * @see DiskSpillWriter
 * @see SpillReplayService
 */
final class SpillStorageFactoryDecorator implements StorageFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger(SpillStorageFactoryDecorator.class);

    /** Defaults of {@code onec.log.shutdown.*}, used by the overload that is not given them. */
    private static final int DEFAULT_GRACEFUL_TIMEOUT_SEC = 30;
    private static final int DEFAULT_FORCE_TIMEOUT_SEC = 5;

    private final StorageFactory delegate;
    private final OnecLogSpillProperties spillConfig;
    private final @Nullable ExportMetrics metrics;
    private final CloseBudget closeBudget;

    SpillStorageFactoryDecorator(StorageFactory delegate,
                                 OnecLogSpillProperties spillConfig,
                                 @Nullable ExportMetrics metrics) {
        this(delegate, spillConfig, metrics, DEFAULT_GRACEFUL_TIMEOUT_SEC, DEFAULT_FORCE_TIMEOUT_SEC);
    }

    /**
     * @param gracefulTimeoutSec {@code onec.log.shutdown.graceful-timeout-sec}
     * @param forceTimeoutSec    {@code onec.log.shutdown.force-timeout-sec}
     */
    SpillStorageFactoryDecorator(StorageFactory delegate,
                                 OnecLogSpillProperties spillConfig,
                                 @Nullable ExportMetrics metrics,
                                 int gracefulTimeoutSec,
                                 int forceTimeoutSec) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.spillConfig = Objects.requireNonNull(spillConfig, "spillConfig must not be null");
        this.metrics = metrics;
        // Computed once per bean, not per infobase: wrapWithSpill runs for every createStorage call.
        // Mirrors EventLogExporter.closeResourcesInParallel, which is the budget being shared.
        this.closeBudget = new CloseBudget(
                spillConfig.getCloseDrainTimeoutMs(),
                Math.max(1L, (long) gracefulTimeoutSec + forceTimeoutSec) * 1000L);

        if ((spillConfig.getDirectory() == null || spillConfig.getDirectory().isBlank())
                && LOGGER.isWarnEnabled()) {
            LOGGER.warn("Disk spill is ENABLED (onec.log.spill.enabled=true) but no directory is configured "
                    + "(onec.log.spill.directory) — falling back to the system temp directory: {}. "
                    + "On a restart this directory may be wiped (data loss), and during a prolonged backend "
                    + "outage the buffer is capped at {} MB → eviction drops the oldest spill (RPO breach). "
                    + "Set onec.log.spill.directory to a persistent volume in production. "
                    + "See docs/design/spill-rpo.md.",
                    System.getProperty("java.io.tmpdir"), spillConfig.getMaxSizeMb());
        }
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        return wrapWithSpill(delegate.createStorage(databaseName), databaseName, null);
    }

    @Override
    public EventLogWriter createStorage(String databaseName, @Nullable String storageId) {
        // storageId is deliberately NOT passed as a qualifier: it is shared across info bases, which
        // is the very root of the isolation defect this class had. An unqualified caller lands in the
        // shared sentinel directory instead — honest, and no worse than before.
        return wrapWithSpill(delegate.createStorage(databaseName, storageId), databaseName, null);
    }

    @Override
    public EventLogWriter createStorage(String databaseName, @Nullable String storageId,
                                        @Nullable String storageQualifier) {
        return wrapWithSpill(delegate.createStorage(databaseName, storageId, storageQualifier),
                databaseName, storageQualifier);
    }

    /**
     * {@inheritDoc}
     *
     * @deprecated since 2.6.1, scheduled for removal in 3.0 together with
     * {@link StorageFactory#createStorages(String, java.util.List)} — no production caller; multi-storage
     * uses one isolated exporter per {@code storageId}.
     */
    // removal: overrides and delegates to the deprecated-for-removal StorageFactory#createStorages
    // and CompositeEventLogWriter until both are removed in the 3.0 sweep.
    @SuppressWarnings("removal")
    @Deprecated(since = "2.6.1", forRemoval = true)
    @Override
    public EventLogWriter createStorages(String databaseName, List<String> storageIds) {
        if (storageIds == null || storageIds.size() <= 1) {
            return createStorage(databaseName,
                    storageIds != null && !storageIds.isEmpty() ? storageIds.getFirst() : null);
        }
        List<EventLogWriter> writers = storageIds.stream()
                .map(id -> wrapWithSpill(delegate.createStorage(databaseName, id), databaseName, null))
                .toList();
        return new CompositeEventLogWriter(writers);
    }

    @SuppressWarnings("java:S2095") // SpillReplayService lifecycle managed by FallbackEventLogWriter
    private EventLogWriter wrapWithSpill(EventLogWriter primaryWriter, String databaseName,
                                         @Nullable String storageQualifier) {
        // File storage writes to the local disk — the same failure point as the spill buffer. Wrapping it
        // would add no durability (a disk loss takes out both) while doubling writes and advancing the
        // cursor on a false "durable" signal. Hard-disable spill for it and tell the operator why.
        if (primaryWriter instanceof FileStorage) {
            LOGGER.warn("Spill buffer disabled for file storage (database: {}): the spill buffer and file "
                    + "storage share the same local disk, so spill provides no extra durability. Use a "
                    + "remote storage backend if at-least-once delivery during outages is required.",
                    databaseName);
            return primaryWriter;
        }

        String destination = StorageDestinationResolver.resolve(primaryWriter);
        // Adoption of a pre-isolation directory has to happen BEFORE the writer is built: its
        // constructor seeds both the size budget and the file-name sequence from one directory
        // listing, and anything adopted later would be invisible to both.
        Path spillDirectory = StorageNameUtils.resolveSpillDirectoryWithMigration(
                OnecLogSpillProperties.resolveBaseDirectory(spillConfig.getDirectory()),
                destination, databaseName, storageQualifier);

        DiskSpillWriter spillWriter = new DiskSpillWriter(
                spillDirectory, spillConfig.getMaxSizeMb(), destination, metrics);

        long pendingFiles = spillWriter.getPendingFileCount();
        if (pendingFiles > 0) {
            LOGGER.warn("Found {} pending spill files ({} bytes) from previous run for {} (database: {})",
                    pendingFiles, spillWriter.getPendingBytes(), destination, databaseName);
        }

        Supplier<CircuitBreaker.State> storageStateSupplier = resolveStorageStateSupplier(primaryWriter);

        SpillReplayService replayService = new SpillReplayService(
                spillWriter, primaryWriter, storageStateSupplier, destination, metrics, null,
                new SpillReplayService.Settings(spillConfig.getReplayIntervalSeconds(),
                        spillConfig.getTtlHours(), spillConfig.isEvictionEnabled(),
                        spillConfig.getQuarantineAfterFailures(), databaseName, storageQualifier));

        if (metrics != null) {
            metrics.registerSpillGauges(destination, databaseName, storageQualifier,
                    new ExportMetrics.SpillGaugeSources(
                            spillWriter::getPendingFileCount,
                            spillWriter::getPendingBytes,
                            spillWriter::getTempFileBytes,
                            spillWriter::getQuarantineFileCount,
                            spillWriter::getQuarantineBytes,
                            replayService::oldestHeldAgeSeconds));
        }

        LOGGER.info("Spill buffer enabled for {} (database: {}, qualifier: {}, directory: {}, maxSize: {}MB)",
                destination, databaseName, storageQualifier, spillDirectory, spillConfig.getMaxSizeMb());

        return new FallbackEventLogWriter(primaryWriter, spillWriter, replayService, metrics, destination,
                null, closeBudget);
    }

    Supplier<CircuitBreaker.State> resolveStorageStateSupplier(EventLogWriter writer) {
        if (writer instanceof CircuitBreakerAware aware) {
            return aware::getCircuitBreakerState;
        }
        LOGGER.info("Storage writer {} does not implement CircuitBreakerAware, "
                + "spill replay will always attempt replay", writer.getClass().getSimpleName());
        return () -> CircuitBreaker.State.CLOSED;
    }

}
