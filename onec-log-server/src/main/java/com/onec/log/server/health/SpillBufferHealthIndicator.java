package com.onec.log.server.health;

import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.starter.OnecLogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import com.onec.log.starter.properties.OnecLogSpillProperties;

/**
 * Health indicator for the disk spill buffer.
 *
 * <p>Reports the number of pending spill files, total directory size,
 * and usage percentage relative to the configured maximum. Status is
 * reported as DOWN when usage exceeds 90% of the configured max size.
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
    private static final long REFRESH_INTERVAL_SECONDS = 30;
    private static final String DETAIL_DIRECTORY = "directory";

    private final Path spillBaseDirectory;
    private final long maxSizeBytes;
    private final ScheduledExecutorService scheduler;

    private final AtomicReference<SpillStats> cachedStats = new AtomicReference<>(new SpillStats(0L, 0));
    private volatile Instant lastUpdate = Instant.EPOCH;

    public SpillBufferHealthIndicator(OnecLogProperties properties) {
        OnecLogSpillProperties spillConfig = properties.getSpill();
        this.spillBaseDirectory = OnecLogSpillProperties.resolveBaseDirectory(spillConfig.getDirectory());
        this.maxSizeBytes = spillConfig.getMaxSizeMb() * 1024L * 1024L;

        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "spill-health-stats");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleWithFixedDelay(
                this::refreshStats, 0, REFRESH_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public Health health() {
        SpillStats stats = cachedStats.get();
        double usagePercent = maxSizeBytes > 0 ? (double) stats.totalSize / maxSizeBytes * 100.0 : 0.0;
        long stalenessSeconds = Duration.between(lastUpdate, Instant.now()).toSeconds();

        Health.Builder builder = usagePercent >= USAGE_THRESHOLD * 100.0 ? Health.down() : Health.up();

        return builder
                .withDetail(DETAIL_DIRECTORY, spillBaseDirectory.toString())
                .withDetail("pendingFiles", stats.fileCount)
                .withDetail("sizeBytes", stats.totalSize)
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

    private void refreshStats() {
        try {
            if (!Files.exists(spillBaseDirectory)) {
                cachedStats.set(new SpillStats(0L, 0));
                lastUpdate = Instant.now();
                return;
            }
            cachedStats.set(calculateStats());
            lastUpdate = Instant.now();
        } catch (Exception e) {
            logger.warn("Failed to refresh spill buffer stats: {}", e.getMessage());
        }
    }

    private SpillStats calculateStats() throws IOException {
        long totalSize = 0L;
        int fileCount = 0;

        try (Stream<Path> subdirs = Files.list(spillBaseDirectory)) {
            List<Path> directories = subdirs.filter(Files::isDirectory).toList();
            for (Path subdir : directories) {
                try (Stream<Path> dbDirs = Files.list(subdir)) {
                    List<Path> dbDirectories = dbDirs.filter(Files::isDirectory).toList();
                    for (Path dbDir : dbDirectories) {
                        try (Stream<Path> files = Files.list(dbDir)) {
                            List<Path> spillFiles = files
                                    .filter(Files::isRegularFile)
                                    .filter(DiskSpillWriter::isSpillFile)
                                    .toList();
                            for (Path file : spillFiles) {
                                totalSize += safeFileSize(file);
                                fileCount++;
                            }
                        }
                    }
                }
            }
        }
        return new SpillStats(totalSize, fileCount);
    }

    private long safeFileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException _) {
            return 0L;
        }
    }

    record SpillStats(long totalSize, int fileCount) {}
}
