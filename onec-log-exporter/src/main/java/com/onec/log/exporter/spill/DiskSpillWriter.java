package com.onec.log.exporter.spill;

import tools.jackson.databind.json.JsonMapper;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * WAL-like disk spill buffer for event log items.
 *
 * <p>Writes batches of {@link EventLogItem} to JSON Lines files in a configurable directory.
 * Each batch is written to a separate file with atomic write semantics (temp file + rename).
 *
 * <p>Key features:
 * <ul>
 *   <li>One file per batch with naming convention: {@code spill-{timestamp}-{sequence}.jsonl}</li>
 *   <li>Atomic writes using temp file and move to prevent partial files</li>
 *   <li>Thread-safe with {@link ReentrantReadWriteLock}</li>
 *   <li>Configurable max directory size; exceeding the limit causes batches to be dropped</li>
 * </ul>
 *
 * @see SpillReplayService
 * @see FallbackEventLogWriter
 */
public final class DiskSpillWriter implements AutoCloseable {

    private static final String SPILL_FILE_PREFIX = "spill-";
    private static final String SPILL_FILE_SUFFIX = ".jsonl";
    private static final String TEMP_FILE_SUFFIX = ".tmp";
    static final String SPILL_FILE_GLOB = SPILL_FILE_PREFIX + "*" + SPILL_FILE_SUFFIX;

    public static boolean isSpillFile(Path path) {
        String name = path.getFileName().toString();
        return name.startsWith(SPILL_FILE_PREFIX) && name.endsWith(SPILL_FILE_SUFFIX);
    }

    private static final JsonMapper MAPPER = ObjectMapperFactory.createDefault();

    private final Logger logger;
    private final Path spillDirectory;
    private final long maxSizeBytes;
    private final String destination;
    private final @Nullable ExportMetrics metrics;
    private final AtomicLong sequence = new AtomicLong(0);
    private final AtomicLong currentSizeBytes = new AtomicLong(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    /**
     * Creates a new disk spill writer.
     *
     * @param spillDirectory directory where spill files are written; created if it does not exist
     * @param maxSizeMb      maximum total size of spill files in megabytes
     * @param destination    storage backend name for metrics tagging
     * @param metrics        export metrics for recording spill events; may be null
     */
    public DiskSpillWriter(Path spillDirectory, long maxSizeMb, String destination,
                           @Nullable ExportMetrics metrics) {
        this(spillDirectory, maxSizeMb, destination, metrics, null);
    }

    /**
     * Creates a new disk spill writer with an optional logger.
     *
     * @param spillDirectory directory where spill files are written; created if it does not exist
     * @param maxSizeMb      maximum total size of spill files in megabytes
     * @param destination    storage backend name for metrics tagging
     * @param metrics        export metrics for recording spill events; may be null
     * @param logger         logger to use; if null, a default logger is created
     */
    public DiskSpillWriter(Path spillDirectory, long maxSizeMb, String destination,
                           @Nullable ExportMetrics metrics, @Nullable Logger logger) {
        this.spillDirectory = Objects.requireNonNull(spillDirectory, "spillDirectory must not be null");
        if (maxSizeMb <= 0) {
            throw new IllegalArgumentException("maxSizeMb must be > 0");
        }
        this.maxSizeBytes = maxSizeMb * 1024L * 1024L;
        this.destination = Objects.requireNonNull(destination, "destination must not be null");
        this.metrics = metrics;
        this.logger = logger != null ? logger : LoggerFactory.getLogger(DiskSpillWriter.class);
        initCurrentSize();
    }

    private void initCurrentSize() {
        try {
            this.currentSizeBytes.set(calculateDirectorySize());
            this.sequence.set(findMaxSequence());
        } catch (IOException _) {
            this.currentSizeBytes.set(0L);
        }
    }

    private long findMaxSequence() throws IOException {
        if (!Files.exists(spillDirectory)) {
            return 0L;
        }
        long maxSeq = 0L;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(spillDirectory, SPILL_FILE_GLOB)) {
            for (Path path : stream) {
                String name = path.getFileName().toString();
                int lastDash = name.lastIndexOf('-');
                if (lastDash > 0) {
                    String seqStr = name.substring(lastDash + 1, name.length() - SPILL_FILE_SUFFIX.length());
                    try {
                        maxSeq = Math.max(maxSeq, Long.parseLong(seqStr));
                    } catch (NumberFormatException _) {
                        // skip malformed file names
                    }
                }
            }
        }
        return maxSeq;
    }

    /**
     * Writes a batch of event log items to a spill file.
     *
     * <p>Throws {@link SpillBufferFullException} if the buffer is full or the batch
     * would exceed the configured limit. The caller must treat this as a hard drop —
     * neither primary storage nor disk persisted the data.
     *
     * <p>A write after {@link #close()} is rejected rather than accepted-and-ignored, and the same
     * rule applies: the batch reached neither storage nor disk, so the caller owns it as a terminal
     * drop and must account it. This matters because the rejection is unchecked — a caller that
     * only handles the two documented checked exceptions lets it escape, and the batch then goes
     * unaccounted (issue #37).
     *
     * @param items the batch of events to spill; must not be null or empty
     * @return the path of the spill file written, or {@code null} if {@code items} was empty
     * @throws IOException                 if an I/O error occurs during writing
     * @throws SpillBufferFullException    if the buffer is full and items were dropped
     * @throws SpillClosedException        if this writer is already closed
     */
    public Path write(List<EventLogItem> items) throws IOException {
        Objects.requireNonNull(items, "items must not be null");
        if (items.isEmpty()) {
            return null;
        }
        if (closed.get()) {
            throw new SpillClosedException(destination);
        }

        lock.writeLock().lock();
        try {
            ensureDirectoryExists();

            long size = currentSizeBytes.get();
            if (size >= maxSizeBytes) {
                if (metrics != null) {
                    metrics.recordSpillBufferFull(destination);
                    metrics.recordSpillDropped(destination, items.size());
                }
                throw new SpillBufferFullException(items.size(),
                        "Spill buffer full (" + size + " bytes >= " + maxSizeBytes
                                + " bytes limit), dropping " + items.size() + " items for " + destination);
            }

            SpillWriteResult result = writeAtomically(items);
            if (result.bytes() == 0) {
                if (metrics != null) {
                    metrics.recordSpillBufferFull(destination);
                    metrics.recordSpillDropped(destination, items.size());
                }
                throw new SpillBufferFullException(items.size(),
                        "Spill batch would exceed buffer limit (current "
                                + currentSizeBytes.get() + " bytes, max " + maxSizeBytes
                                + " bytes), dropping " + items.size() + " items for " + destination);
            }
            currentSizeBytes.addAndGet(result.bytes());

            if (metrics != null) {
                metrics.recordSpilled(destination, items.size());
            }
            logger.debug("Spilled {} items for {}", items.size(), destination);
            return result.file();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Result of an atomic spill write: bytes persisted (0 = rejected/overflow) and the target file. */
    private record SpillWriteResult(long bytes, @Nullable Path file) {}

    /**
     * Lists all spill files in the directory sorted by name (creation order).
     *
     * @return sorted list of spill file paths
     * @throws IOException if an I/O error occurs
     */
    public List<Path> listSpillFiles() throws IOException {
        lock.readLock().lock();
        try {
            if (!Files.exists(spillDirectory)) {
                return List.of();
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(spillDirectory, SPILL_FILE_GLOB)) {
                return StreamSupport.stream(stream.spliterator(), false)
                        .sorted()
                        .toList();
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Reads event log items from a spill file.
     *
     * @param spillFile the spill file to read
     * @return list of event log items
     * @throws IOException if an I/O error occurs
     */
    public List<EventLogItem> read(Path spillFile) throws IOException {
        Objects.requireNonNull(spillFile, "spillFile must not be null");
        lock.readLock().lock();
        try (Stream<String> lines = Files.lines(spillFile)) {
            return lines
                    .filter(line -> !line.isBlank())
                    .map(this::deserializeItem)
                    .filter(Objects::nonNull)
                    .toList();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Deletes a spill file after successful replay.
     *
     * @param spillFile the file to delete
     * @throws IOException if an I/O error occurs
     */
    public void delete(Path spillFile) throws IOException {
        Objects.requireNonNull(spillFile, "spillFile must not be null");
        lock.writeLock().lock();
        try {
            long size = fileSize(spillFile);
            if (Files.deleteIfExists(spillFile)) {
                currentSizeBytes.updateAndGet(current -> Math.max(0, current - size));
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns the number of pending spill files.
     *
     * @return count of spill files in the directory
     */
    public int getPendingFileCount() {
        try {
            return listSpillFiles().size();
        } catch (IOException _) {
            return 0;
        }
    }

    /**
     * Returns the total size of pending spill files in bytes.
     *
     * @return total size in bytes
     */
    public long getPendingBytes() {
        return currentSizeBytes.get();
    }

    public void recalculateSize() {
        lock.writeLock().lock();
        try {
            long actualSize = calculateDirectorySize();
            long tracked = currentSizeBytes.getAndSet(actualSize);
            if (tracked != actualSize) {
                logger.debug("Recalculated spill size for {}: tracked={}, actual={}",
                        destination, tracked, actualSize);
            }
        } catch (IOException e) {
            logger.warn("Failed to recalculate spill directory size for {}: {}",
                    destination, e.getMessage());
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Cleans up spill files based on TTL and size eviction.
     *
     * @param ttlHours   delete files older than this many hours; 0 disables TTL cleanup
     * @param eviction   if true, evict oldest files when directory exceeds maxSizeBytes
     * @return cleanup result with counts and freed bytes
     */
    public CleanupResult cleanup(long ttlHours, boolean eviction) {
        lock.writeLock().lock();
        try {
            if (!Files.exists(spillDirectory)) {
                return CleanupResult.NONE;
            }

            List<SpillFileEntry> entries = listSpillFileEntries();
            if (entries.isEmpty()) {
                return CleanupResult.NONE;
            }

            Removed byTtl = deleteExpiredEntries(entries, ttlHours);
            Removed byEviction = evictOldestEntries(entries, eviction);

            return new CleanupResult(byTtl.count(), byEviction.count(),
                    byTtl.freedBytes() + byEviction.freedBytes());
        } catch (IOException e) {
            logger.warn("Failed to cleanup spill directory for {}: {}", destination, e.getMessage());
            return CleanupResult.NONE;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Number of spill files removed in one pass and the bytes they freed. */
    private record Removed(int count, long freedBytes) {}

    /** Deletes (and removes from {@code entries}) files older than the TTL; no-op when ttlHours &le; 0. */
    private Removed deleteExpiredEntries(List<SpillFileEntry> entries, long ttlHours) {
        if (ttlHours <= 0) {
            return new Removed(0, 0L);
        }
        long cutoff = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(ttlHours);
        int deleted = 0;
        long freedBytes = 0L;
        var it = entries.iterator();
        while (it.hasNext()) {
            SpillFileEntry entry = it.next();
            if (entry.timestamp <= cutoff) {
                freedBytes += deleteQuietly(entry.path);
                deleted++;
                it.remove();
            }
        }
        return new Removed(deleted, freedBytes);
    }

    /** Evicts oldest-first while the directory exceeds {@code maxSizeBytes}; no-op unless eviction is requested. */
    private Removed evictOldestEntries(List<SpillFileEntry> entries, boolean eviction) {
        if (!eviction || currentSizeBytes.get() <= maxSizeBytes || entries.isEmpty()) {
            return new Removed(0, 0L);
        }
        entries.sort(Comparator.comparingLong(e -> e.timestamp));
        int deleted = 0;
        long freedBytes = 0L;
        for (SpillFileEntry entry : entries) {
            if (currentSizeBytes.get() <= maxSizeBytes) {
                break;
            }
            freedBytes += deleteQuietly(entry.path);
            deleted++;
        }
        return new Removed(deleted, freedBytes);
    }

    private List<SpillFileEntry> listSpillFileEntries() throws IOException {
        List<SpillFileEntry> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(spillDirectory, SPILL_FILE_GLOB)) {
            for (Path path : stream) {
                long ts = extractTimestamp(path);
                if (ts > 0) {
                    entries.add(new SpillFileEntry(path, ts));
                }
            }
        }
        return entries;
    }

    static long extractTimestamp(Path path) {
        String name = path.getFileName().toString();
        int prefixEnd = SPILL_FILE_PREFIX.length();
        int dashAfterTs = name.indexOf('-', prefixEnd);
        if (dashAfterTs <= prefixEnd) {
            return -1;
        }
        try {
            return Long.parseLong(name.substring(prefixEnd, dashAfterTs));
        } catch (NumberFormatException _) {
            return -1;
        }
    }

    private long deleteQuietly(Path path) {
        try {
            long size = fileSize(path);
            if (Files.deleteIfExists(path)) {
                currentSizeBytes.updateAndGet(current -> Math.max(0, current - size));
                return size;
            }
        } catch (IOException _) {
            logger.debug("Failed to delete spill file during cleanup: {}", path);
        }
        return 0L;
    }

    private record SpillFileEntry(Path path, long timestamp) {}

    public record CleanupResult(int deletedByTtl, int deletedByEviction, long freedBytes) {
        static final CleanupResult NONE = new CleanupResult(0, 0, 0L);

        public boolean hasDeleted() {
            return deletedByTtl > 0 || deletedByEviction > 0;
        }
    }

    @Override
    public void close() {
        closed.set(true);
    }

    private SpillWriteResult writeAtomically(List<EventLogItem> items) throws IOException {
        // Pre-check: skip I/O if the batch clearly won't fit. Uses a rough estimate
        // (1KB/item) to avoid writing + forcing data that will be discarded on overflow.
        // This is intentionally conservative: a typical EventLogItem serializes to
        // 800-1200+ bytes as JSON, so 1KB reduces false-positive rejections while
        // still catching most overflow cases before disk I/O.
        // maxSizeBytes is therefore a soft limit: a batch of larger-than-1KB items can pass
        // this estimate yet push the directory a single batch past the cap (the post-write
        // tempSize check below still rejects the batch). This overshoot is accepted by design.
        long estimatedSize = (long) items.size() * 1024;
        if (currentSizeBytes.get() + estimatedSize > maxSizeBytes) {
            return new SpillWriteResult(0, null);
        }

        long timestamp = System.currentTimeMillis();
        long seq = sequence.incrementAndGet();
        String fileName = SPILL_FILE_PREFIX + timestamp + "-" + seq + SPILL_FILE_SUFFIX;
        Path targetFile = spillDirectory.resolve(fileName);
        Path tempFile = spillDirectory.resolve(fileName + TEMP_FILE_SUFFIX);

        try {
            try (FileChannel channel = FileChannel.open(tempFile,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE);
                 OutputStream os = new BufferedOutputStream(Channels.newOutputStream(channel))) {
                for (EventLogItem item : items) {
                    byte[] json = MAPPER.writeValueAsBytes(SpillRecord.from(item));
                    os.write(json);
                    os.write('\n');
                }
                os.flush();
                // Force data + metadata to disk before atomic rename — protects against
                // data loss on power failure when the OS page cache hasn't flushed yet.
                channel.force(true);
            }

            long tempSize = fileSize(tempFile);
            if (currentSizeBytes.get() + tempSize > maxSizeBytes) {
                return new SpillWriteResult(0, null);
            }

            try {
                Files.move(tempFile, targetFile,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException _) {
                logger.debug("Atomic move not supported, falling back to regular move");
                Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
            }
            // channel.force(true) only made the file's own data+metadata durable; the rename
            // adds/replaces a directory entry that POSIX does not fsync implicitly. Without this
            // the spill file can vanish on power loss after the watermark already advanced past
            // the batch (spill counts as durable) — silent data loss. fsync the directory to
            // close that window.
            fsyncDirectory();
            return new SpillWriteResult(fileSize(targetFile), targetFile);
        } finally {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException _) {
                logger.debug("Failed to delete temp file: {}", tempFile);
            }
        }
    }

    /**
     * Best-effort fsync of the spill directory so a rename is durable across power loss.
     *
     * <p>Only the spill (failure) path pays this cost, not the hot write path, so the extra
     * fsync is acceptable for WAL-grade durability. On Linux opening the directory as a
     * {@link FileChannel} and forcing it persists the directory entry. On platforms that do
     * not support opening a directory channel (e.g. Windows) the open throws and we treat it
     * as a no-op — there is no portable JDK API for directory fsync.
     */
    private void fsyncDirectory() {
        try (FileChannel dir = FileChannel.open(spillDirectory, StandardOpenOption.READ)) {
            dir.force(true);
        } catch (IOException e) {
            logger.debug("Directory fsync skipped for {}: {}", spillDirectory, e.getMessage());
        }
    }

    private @Nullable EventLogItem deserializeItem(String line) {
        try {
            SpillRecord spillRecord = MAPPER.readValue(line, SpillRecord.class);
            return spillRecord.toEventLogItem();
        } catch (Exception e) {
            logger.warn("Failed to deserialize spill line: {}", e.getMessage());
            return null;
        }
    }

    record SpillRecord(
            String fileName,
            long endPosition,
            long lgfEndPosition,
            long id,
            LocalDateTime dateTime,
            TransactionStatus transactionStatus,
            LocalDateTime transactionDateTime,
            long transactionNumber,
            String userUuid,
            String user,
            String computer,
            String application,
            long connection,
            String event,
            Severity severity,
            String comment,
            String metadataUuid,
            String metadata,
            String data,
            String dataPresentation,
            String server,
            int mainPort,
            int addPort,
            long session
    ) {
        static SpillRecord from(EventLogItem item) {
            return new SpillRecord(
                    item.getFileName(),
                    item.getEndPosition(),
                    item.getLgfEndPosition(),
                    item.getId(),
                    item.getDateTime(),
                    item.getTransactionStatus(),
                    item.getTransactionDateTime(),
                    item.getTransactionNumber(),
                    item.getUserUuid(),
                    item.getUser(),
                    item.getComputer(),
                    item.getApplication(),
                    item.getConnection(),
                    item.getEvent(),
                    item.getSeverity(),
                    item.getComment(),
                    item.getMetadataUuid(),
                    item.getMetadata(),
                    item.getData(),
                    item.getDataPresentation(),
                    item.getServer(),
                    item.getMainPort(),
                    item.getAddPort(),
                    item.getSession()
            );
        }

        EventLogItem toEventLogItem() {
            return new EventLogItem(
                    fileName, endPosition, lgfEndPosition, id,
                    dateTime, transactionStatus, transactionDateTime, transactionNumber,
                    userUuid, user, computer, application,
                    connection, event, severity, comment,
                    metadataUuid, metadata, data, dataPresentation,
                    server, mainPort, addPort, session
            );
        }
    }

    private void ensureDirectoryExists() throws IOException {
        if (!Files.exists(spillDirectory)) {
            Files.createDirectories(spillDirectory);
            logger.debug("Created spill directory: {}", spillDirectory);
        }
    }

    private long calculateDirectorySize() throws IOException {
        if (!Files.exists(spillDirectory)) {
            return 0L;
        }
        try (Stream<Path> files = Files.list(spillDirectory)) {
            return files
                    .filter(p -> p.getFileName().toString().startsWith(SPILL_FILE_PREFIX)
                            && p.getFileName().toString().endsWith(SPILL_FILE_SUFFIX))
                    .mapToLong(this::fileSize)
                    .sum();
        }
    }

    private long fileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException _) {
            return 0L;
        }
    }
}
