package com.onec.log.exporter.file;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * File-based storage implementation for event log export.
 *
 * <p>Writes event log items to local files in JSON Lines, CSV, or structured log format.
 * Supports file rotation by size and file-based cursor for crash recovery.
 */
public class FileStorage implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter {

    private static final Logger defaultLogger = LoggerFactory.getLogger(FileStorage.class);
    private static final DateTimeFormatter FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm");
    private static final long BYTES_PER_MB = 1024L * 1024L;

    private final FileStorageSettings settings;
    private final LogstashCursorStorage cursorStorage;
    private final Logger logger;
    private final ExecutorService executorService;
    private final FileSyncer syncer;
    private final ReentrantLock fileLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean csvHeaderWritten = new AtomicBoolean(false);
    private final AtomicReference<Path> currentFilePath;

    public FileStorage(FileStorageSettings settings, Path cursorFilePath,
                       @Nullable Logger logger) {
        this(settings, cursorFilePath, logger,
                Objects.requireNonNull(settings, "settings must not be null").isFsync()
                        ? FileSyncer.DEFAULT : FileSyncer.NOOP);
    }

    /** @apiNote Exposed for tests, which need to observe fsync calls — they are invisible otherwise. */
    FileStorage(FileStorageSettings settings, Path cursorFilePath,
                @Nullable Logger logger, FileSyncer syncer) {
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.logger = logger != null ? logger : defaultLogger;
        this.syncer = Objects.requireNonNull(syncer, "syncer must not be null");
        this.executorService = Executors.newVirtualThreadPerTaskExecutor();
        this.cursorStorage = new LogstashCursorStorage(
                Objects.requireNonNull(cursorFilePath, "cursorFilePath must not be null"),
                this.logger);
        this.currentFilePath = new AtomicReference<>(resolveCurrentFilePath());

        ensureOutputDirectory();
        this.logger.info("FileStorage initialized: directory={}, format={}, maxSize={}MB, rotation={}",
                settings.getOutputDirectory(), settings.getFormat(),
                settings.getMaxFileSizeMb(), settings.isRotationEnabled());
        if (!settings.isFsync()) {
            this.logger.info("FileStorage durability is DISABLED (onec.log.file.fsync=false) for {}: "
                    + "events stay in the OS page cache while the cursor is written synchronously, "
                    + "so a power loss can leave a gap the cursor has already passed",
                    settings.getOutputDirectory());
        }
    }

    /** @apiNote Exposed for tests: the syncer is derived from settings and otherwise unobservable. */
    FileSyncer syncerForTest() {
        return syncer;
    }

    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(@NotNull List<EventLogItem> entities) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(
                    new FileStorageException("FileStorage is already closed"));
        }
        return CompletableFuture.runAsync(() -> writeSync(entities), executorService);
    }

    @Override
    public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        return cursorStorage.readPositionAsync();
    }

    @Override
    public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
        if (position == null) {
            return CompletableFuture.completedFuture(null);
        }
        if (closed.get()) {
            return CompletableFuture.failedFuture(
                    new FileStorageException("FileStorage is already closed"));
        }
        // Driven by the exporter's gap-free watermark, decoupled from the data write.
        return CompletableFuture.runAsync(() -> {
            cursorStorage.savePositionSync(position);
            cursorStorage.flush();
        }, executorService);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        cursorStorage.close();
        executorService.close();
        logger.debug("FileStorage closed");
    }

    private void writeSync(List<EventLogItem> entities) {
        if (entities.isEmpty()) {
            return;
        }
        fileLock.lock();
        try {
            checkRotation();
            Path filePath = currentFilePath.get();
            ensureOutputDirectory();

            // Sampled before the channel is opened, which is what creates the file. checkRotation
            // only swaps currentFilePath; the entry appears here, so asking afterwards would always
            // say "existed" and the directory would never be synced.
            boolean isNewFile = Files.notExists(filePath);

            try (FileChannel channel = FileChannel.open(filePath,
                         StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
                 BufferedWriter writer = new BufferedWriter(
                         Channels.newWriter(channel, StandardCharsets.UTF_8))) {

                if (settings.getFormat() == FileExportFormat.CSV
                        && csvHeaderWritten.compareAndSet(false, true)
                        && Files.size(filePath) == 0) {
                    writer.write(FileOutputFormatter.CSV_HEADER);
                    writer.newLine();
                }

                for (EventLogItem item : entities) {
                    String line = FileOutputFormatter.format(item, settings.getFormat());
                    writer.write(line);
                    writer.newLine();
                }

                // Push the writer's buffer into the channel first: forcing before this would sync
                // an empty channel and leave the batch sitting in the buffer until close().
                writer.flush();
                syncer.force(channel);
            }

            if (isNewFile) {
                forceDirectoryQuietly(filePath.getParent());
            }

            // Cursor persistence is driven by the exporter's gap-free watermark via
            // saveEventLogPositionAsync, decoupled from the data write. The ordering that matters —
            // data durable before the cursor moves — holds because the watermark is only confirmed
            // after this future completes.
            logger.debug("Wrote {} events to {}", entities.size(), filePath.getFileName());
        } catch (IOException e) {
            throw new FileStorageException("Failed to write events to file: " + currentFilePath.get(), e);
        } finally {
            fileLock.unlock();
        }
    }

    /**
     * Fsyncs the directory entry of a freshly created file, tolerating platforms that refuse.
     *
     * <p>Opening a directory as a channel is not portable: Windows throws. There is nothing to
     * report there — NTFS journals directory entries regardless — so the failure is logged at DEBUG
     * and the write still counts as successful. Data durability is unaffected either way: it was
     * already forced above.
     */
    private void forceDirectoryQuietly(@Nullable Path directory) {
        if (directory == null) {
            return;
        }
        try {
            syncer.forceDirectory(directory);
        } catch (IOException e) {
            logger.debug("Could not fsync directory {} (not supported on this platform?): {}",
                    directory, e.getMessage());
        }
    }

    private void checkRotation() {
        if (!settings.isRotationEnabled() || settings.getMaxFileSizeMb() <= 0) {
            return;
        }
        try {
            Path current = currentFilePath.get();
            if (Files.exists(current)
                    && Files.size(current) >= settings.getMaxFileSizeMb() * BYTES_PER_MB) {
                logger.info("File size limit reached ({}MB), rotating: {}",
                        settings.getMaxFileSizeMb(), current.getFileName());
                currentFilePath.set(resolveCurrentFilePath());
                csvHeaderWritten.set(false);
            }
        } catch (IOException e) {
            logger.warn("Failed to check file size for rotation: {}", e.getMessage());
        }
    }

    private Path resolveCurrentFilePath() {
        String dbPrefix = settings.getDatabaseName() != null && !settings.getDatabaseName().isEmpty()
                ? settings.getDatabaseName() + "-" : "";
        String qualifier = settings.getStorageQualifier();
        String qualifierPart = qualifier != null && !qualifier.isBlank() ? qualifier + "-" : "";
        String timestamp = LocalDateTime.now().format(FILE_TIMESTAMP);
        String ext = settings.getFormat().extension();
        String baseName = dbPrefix + qualifierPart + "events-" + timestamp;

        Path candidate = settings.getOutputDirectory().resolve(baseName + ext);
        Path current = currentFilePath != null ? currentFilePath.get() : null;
        if (current != null && candidate.equals(current)) {
            int seq = 1;
            do {
                candidate = settings.getOutputDirectory().resolve(baseName + "-" + seq + ext);
                seq++;
            } while (Files.exists(candidate));
        }
        return candidate;
    }

    private void ensureOutputDirectory() {
        try {
            Path dir = settings.getOutputDirectory();
            if (dir != null && !Files.exists(dir)) {
                Files.createDirectories(dir);
                logger.debug("Created output directory: {}", dir);
            }
        } catch (IOException e) {
            throw new FileStorageException("Failed to create output directory: " + settings.getOutputDirectory(), e);
        }
    }
}
