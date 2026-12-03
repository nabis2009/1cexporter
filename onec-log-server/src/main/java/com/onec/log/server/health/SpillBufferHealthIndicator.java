package com.onec.log.server.health;

import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.starter.OnecLogProperties;
import com.onec.log.starter.properties.OnecLogSpillProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Health indicator for the disk spill buffer.
 *
 * <p>Reports the number of pending spill files, total directory size,
 * and usage percentage of the <b>fullest single buffer</b>. Status is reported as:
 * <ul>
 *   <li>{@code DOWN} when the fullest readable buffer reaches or exceeds 90% of the configured max size;</li>
 *   <li>{@code UNKNOWN} when the snapshot has not been refreshed within {@value #STALE_AFTER_INTERVALS}
 *       refresh intervals ({@value #STALE_THRESHOLD_SECONDS}s) or when at least one buffer directory could
 *       not be listed during the last scan — without turning the aggregate {@code /actuator/health} into
 *       {@code DOWN} (Spring Boot's default {@code SimpleStatusAggregator} ranks {@code UP} above
 *       {@code UNKNOWN}), so Docker {@code HEALTHCHECK} does not restart the container over unreadable
 *       directories (#94);</li>
 *   <li>{@code UP} otherwise.</li>
 * </ul>
 *
 * <p><b>Per-directory isolation (#94).</b> Each destination subdirectory, per-exporter buffer directory,
 * and {@code quarantine/} directory is listed independently: an unreadable directory (e.g. {@code 0300}
 * permissions from ADR-0006) increments {@code unreadableDirectories} and the
 * {@code onec.log.spill.health.scan.failures} counter without freezing stats for all remaining buffers.
 *
 * <p><b>Why the fullest buffer and not the total.</b> {@code onec.log.spill.max-size-mb} caps one
 * {@code DiskSpillWriter}, and every exporter owns its own directory, so the tree legitimately holds
 * up to N x max-size-mb with all buffers healthy. Dividing the total by a per-writer cap therefore
 * reported DOWN on a healthy system, and since {@code /actuator/health} backs the container
 * HEALTHCHECK, that meant a restart at the worst possible moment — when the buffers are full because
 * a backend is down.
 *
 * <p><b>What this deliberately does not watch:</b> the aggregate. {@code sizeBytes} and
 * {@code bufferCount} are reported for the operator, but nothing here alerts on total disk usage;
 * Boot's own {@code DiskSpaceHealthIndicator} looks at the working directory, while the spill
 * directory is normally a separate volume. Size the volume as N x max-size-mb — see RUNBOOKS.
 *
 * <p>Statistics are computed by a background thread every 30 seconds
 * to avoid blocking health endpoint requests on large spill directories.
 *
 * <p>Only active when {@code onec.log.spill.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.spill", name = "enabled", havingValue = "true")
public class SpillBufferHealthIndicator implements HealthIndicator, DisposableBean {

    private static final Logger logger = LoggerFactory.getLogger(SpillBufferHealthIndicator.class);
    private static final double USAGE_THRESHOLD = 0.9;
    static final long REFRESH_INTERVAL_SECONDS = 30;
    static final long STALE_AFTER_INTERVALS = 3;
    static final long STALE_THRESHOLD_SECONDS = REFRESH_INTERVAL_SECONDS * STALE_AFTER_INTERVALS;
    static final String SCAN_FAILURES_METRIC = "onec.log.spill.health.scan.failures";
    private static final String DETAIL_DIRECTORY = "directory";

    /**
     * Test seam for listing directory entries: POSIX permissions such as {@code 0300} do not fail under
     * {@code root} in CI containers (same reasoning as {@code DirectorySizer} in ADR-0006).
     */
    @FunctionalInterface
    interface DirectoryLister {
        List<Path> list(Path directory) throws IOException;
    }

    private final Path spillBaseDirectory;
    private final long maxSizeBytes;
    private final Clock clock;
    private final DirectoryLister directoryLister;
    private final @Nullable Counter scanFailuresCounter;
    private final AtomicLong scanFailures = new AtomicLong();
    private final ScheduledExecutorService scheduler;

    private final AtomicReference<Snapshot> snapshot =
            new AtomicReference<>(Snapshot.INITIAL);

    @Autowired
    public SpillBufferHealthIndicator(OnecLogProperties properties,
                                      ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this(properties, meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null,
                Clock.systemUTC(), SpillBufferHealthIndicator::listDirectory, true, REFRESH_INTERVAL_SECONDS);
    }

    public SpillBufferHealthIndicator(OnecLogProperties properties) {
        this(properties, null, Clock.systemUTC(), SpillBufferHealthIndicator::listDirectory,
                true, REFRESH_INTERVAL_SECONDS);
    }

    SpillBufferHealthIndicator(OnecLogProperties properties,
                               @Nullable MeterRegistry meterRegistry,
                               Clock clock,
                               DirectoryLister directoryLister,
                               boolean startScheduler,
                               long refreshIntervalSeconds) {
        OnecLogSpillProperties spillConfig = properties.getSpill();
        this.spillBaseDirectory = OnecLogSpillProperties.resolveBaseDirectory(spillConfig.getDirectory());
        this.maxSizeBytes = spillConfig.getMaxSizeMb() * 1024L * 1024L;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.directoryLister = Objects.requireNonNull(directoryLister, "directoryLister must not be null");
        this.scanFailuresCounter = meterRegistry != null
                ? Counter.builder(SCAN_FAILURES_METRIC)
                        .description("Total failed directory listings during spill buffer health scans")
                        .register(meterRegistry)
                : null;

        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "spill-health-stats");
            t.setDaemon(true);
            return t;
        });
        if (startScheduler) {
            long interval = Math.max(1L, refreshIntervalSeconds);
            this.scheduler.scheduleWithFixedDelay(
                    this::refreshStats, 0, interval, TimeUnit.SECONDS);
        }
    }

    @Override
    public Health health() {
        Snapshot current = snapshot.get();
        SpillStats stats = current.stats();
        // Against the fullest buffer, not the sum: maxSizeBytes caps one writer, and each exporter
        // owns a directory. See the class javadoc.
        double usagePercent =
                maxSizeBytes > 0 ? (double) stats.largestBufferBytes / maxSizeBytes * 100.0 : 0.0;
        Instant updatedAt = current.updatedAt();
        boolean neverUpdated = updatedAt.equals(Instant.EPOCH);
        long stalenessSeconds = Duration.between(updatedAt, clock.instant()).toSeconds();
        boolean stale = neverUpdated || stalenessSeconds > STALE_THRESHOLD_SECONDS;

        Health.Builder builder;
        if (usagePercent >= USAGE_THRESHOLD * 100.0) {
            builder = Health.down();
        } else if (stale || stats.unreadableDirectories > 0) {
            builder = Health.unknown();
        } else {
            builder = Health.up();
        }

        return builder
                .withDetail(DETAIL_DIRECTORY, spillBaseDirectory.toString())
                .withDetail("pendingFiles", stats.fileCount)
                .withDetail("sizeBytes", stats.totalSize)
                .withDetail("largestBufferBytes", stats.largestBufferBytes)
                .withDetail("bufferCount", stats.bufferCount)
                .withDetail("tempFileBytes", stats.tempFileBytes)
                .withDetail("quarantineFiles", stats.quarantineFiles)
                .withDetail("quarantineBytes", stats.quarantineBytes)
                .withDetail("unreadableDirectories", stats.unreadableDirectories)
                .withDetail("scanFailures", scanFailures.get())
                .withDetail("stale", stale)
                .withDetail("maxSizeBytes", maxSizeBytes)
                .withDetail("usagePercent", Math.round(usagePercent * 100.0) / 100.0)
                .withDetail("lastUpdateSeconds", stalenessSeconds)
                .build();
    }

    @Override
    public void destroy() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException _) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // Package-private so a test can drive it synchronously: the scheduler below refreshes in the
    // background, and Awaitility is not available in this module.
    void refreshStats() {
        try {
            if (!Files.exists(spillBaseDirectory)) {
                snapshot.set(new Snapshot(SpillStats.EMPTY, clock.instant()));
                return;
            }
            snapshot.set(new Snapshot(calculateStats(), clock.instant()));
        } catch (Exception e) {
            recordScanFailure();
            logger.warn("Failed to refresh spill buffer stats: {}", e.getMessage());
        } catch (Error e) { // NOSONAR java:S1181 - scheduled task must survive Error instead of cancelling forever (#141)
            recordScanFailure();
            logger.error("Unexpected error refreshing spill buffer stats; scheduled refreshes will continue", e);
        }
    }

    private SpillStats calculateStats() throws IOException {
        ScanAccumulator acc = new ScanAccumulator();
        List<Path> directories = directoryLister.list(spillBaseDirectory).stream()
                .filter(Files::isDirectory)
                .toList();
        for (Path subdir : directories) {
            scanDestinationDirectory(subdir, acc);
        }
        return acc.toStats();
    }

    private void scanDestinationDirectory(Path subdir, ScanAccumulator acc) {
        List<Path> dbDirectories;
        try {
            dbDirectories = directoryLister.list(subdir).stream()
                    .filter(Files::isDirectory)
                    .toList();
        } catch (IOException e) {
            acc.unreadableDirectories++;
            recordScanFailure();
            logger.warn("Failed to list spill destination directory {}: {}", subdir, e.getMessage());
            return;
        }
        for (Path dbDir : dbDirectories) {
            scanBufferDirectory(dbDir, acc);
        }
    }

    private void scanBufferDirectory(Path dbDir, ScanAccumulator acc) {
        List<Path> entries;
        try {
            entries = directoryLister.list(dbDir);
        } catch (IOException e) {
            acc.unreadableDirectories++;
            recordScanFailure();
            logger.warn("Failed to list spill buffer directory {}: {}", dbDir, e.getMessage());
            return;
        }

        long bufferSize = 0L;
        for (Path file : entries) {
            if (!Files.isRegularFile(file)) {
                continue;
            }
            if (DiskSpillWriter.isSpillFile(file)) {
                bufferSize += safeFileSize(file);
                acc.fileCount++;
            } else if (DiskSpillWriter.isSpillTempFile(file)) {
                // Reported, never added to bufferSize: usagePercent is measured
                // against max-size-mb, which caps recoverable data only
                // (ADR-0005). Mixing these bytes in would raise a DOWN — and so a
                // container restart — over files a restart does not remove.
                acc.tempFileBytes += safeFileSize(file);
            }
        }

        // Reported, never in bufferSize and never in the status: quarantine is outside
        // max-size-mb (ADR-0008), and a DOWN would restart the container over files a
        // restart does not clear — it would only add a duplicate to them.
        Path quarantine = dbDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY);
        if (Files.isDirectory(quarantine)) {
            scanQuarantineDirectory(quarantine, acc);
        }

        // Every readable buffer directory (its quarantine/ aside) is one DiskSpillWriter, so its
        // own cap applies to it alone — that is the number health has to compare against.
        acc.bufferCount++;
        acc.totalSize += bufferSize;
        acc.largestBuffer = Math.max(acc.largestBuffer, bufferSize);
    }

    private void scanQuarantineDirectory(Path quarantine, ScanAccumulator acc) {
        try {
            for (Path file : directoryLister.list(quarantine)) {
                if (DiskSpillWriter.isSpillFile(file)) {
                    acc.quarantineBytes += safeFileSize(file);
                    acc.quarantineFiles++;
                }
            }
        } catch (IOException e) {
            acc.unreadableDirectories++;
            recordScanFailure();
            logger.warn("Failed to list spill quarantine directory {}: {}", quarantine, e.getMessage());
        }
    }

    private void recordScanFailure() {
        scanFailures.incrementAndGet();
        if (scanFailuresCounter != null) {
            scanFailuresCounter.increment();
        }
    }

    private static List<Path> listDirectory(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.toList();
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
    }

    private long safeFileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException _) {
            return 0L;
        }
    }

    private static final class ScanAccumulator {
        long totalSize;
        int fileCount;
        long largestBuffer;
        int bufferCount;
        long tempFileBytes;
        int quarantineFiles;
        long quarantineBytes;
        int unreadableDirectories;

        SpillStats toStats() {
            return new SpillStats(totalSize, fileCount, largestBuffer, bufferCount,
                    tempFileBytes, quarantineFiles, quarantineBytes, unreadableDirectories);
        }
    }

    record SpillStats(long totalSize, int fileCount, long largestBufferBytes, int bufferCount,
                      long tempFileBytes, int quarantineFiles, long quarantineBytes,
                      int unreadableDirectories) {
        /** No buffers seen — the value both the initial state and an absent directory report. */
        static final SpillStats EMPTY = new SpillStats(0L, 0, 0L, 0, 0L, 0, 0L, 0);
    }

    /** Atomic stats + timestamp pair so {@link #health()} never sees a torn initial/fresh snapshot. */
    private record Snapshot(SpillStats stats, Instant updatedAt) {
        static final Snapshot INITIAL = new Snapshot(SpillStats.EMPTY, Instant.EPOCH);
    }
}
