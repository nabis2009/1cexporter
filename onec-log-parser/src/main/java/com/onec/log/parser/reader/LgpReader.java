package com.onec.log.parser.reader;

import com.onec.log.converter.BracketsNodeToEventLogItemConverter;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventLogReferenceProvider;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.converter.ReferencedObject;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.BracketsNode;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.ObjectType;
import com.onec.log.parser.BracketsListReader;
import com.onec.log.parser.BracketsParser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

public class LgpReader implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(LgpReader.class);

    private final ReentrantLock lock = new ReentrantLock();
    private BracketsListReader bracketsReader;
    private volatile boolean disposedValue;
    private FileInputStream fileStream;
    private final LgfReader lgfReader;
    private Thread fileWatcherThread;
    private final String lgpPath;
    private final Path lgpFilePath;
    private final String lgpFileName;
    private final EventLogConverter converter;
    private final boolean ownsConverter;
    private final ParserMetrics parserMetrics;
    private long startOffset = 0;

    /**
     * Creates a reader with an externally-provided converter (no metrics).
     *
     * @param lgpPath path to the .lgp file
     * @param lgfReader reference dictionary reader
     * @param converter external converter instance
     */
    public LgpReader(String lgpPath, LgfReader lgfReader, EventLogConverter converter) {
        this(lgpPath, lgfReader, converter, null);
    }

    /**
     * Creates a reader with an externally-provided converter.
     *
     * <p>The converter is NOT owned by this reader and will not be closed on dispose.
     *
     * @param lgpPath path to the .lgp file
     * @param lgfReader reference dictionary reader
     * @param converter external converter instance
     * @param parserMetrics parser metrics, may be null (defaults to NOOP)
     */
    public LgpReader(String lgpPath, LgfReader lgfReader, EventLogConverter converter,
                     @Nullable ParserMetrics parserMetrics) {
        this.lgpPath = Objects.requireNonNull(lgpPath, "lgpPath cannot be null");
        this.lgpFilePath = Path.of(lgpPath);
        this.lgpFileName = lgpFilePath.getFileName().toString();
        this.lgfReader = Objects.requireNonNull(lgfReader, "lgfReader cannot be null");
        this.converter = Objects.requireNonNull(converter, "converter cannot be null");
        this.ownsConverter = false;
        this.parserMetrics = parserMetrics != null ? parserMetrics : ParserMetrics.NOOP;
        logger.debug("Initializing LgpReader for file: {} (external converter)", lgpPath);
    }

    /**
     * Creates a reader with an internally-owned converter built from configuration.
     *
     * <p>The converter is created internally and will be closed when this reader is disposed.
     * When {@code presentationMapper} is null in config, a new instance is created internally.
     *
     * @param config configuration for the reader and its internal converter
     */
    public LgpReader(LgpReaderConfig config) {
        this.lgpPath = config.lgpPath();
        this.lgpFilePath = Path.of(lgpPath);
        this.lgpFileName = lgpFilePath.getFileName().toString();
        this.lgfReader = config.lgfReader();
        this.ownsConverter = true;
        this.parserMetrics = config.parserMetrics() != null ? config.parserMetrics() : ParserMetrics.NOOP;
        logger.debug("Initializing LgpReader for file: {}", lgpPath);

        EventLogReferenceProvider referenceProvider = createReferenceProvider(lgfReader);
        var effectiveMapper = config.presentationMapper() != null
                ? config.presentationMapper() : new EventPresentationMapper();
        this.converter = new BracketsNodeToEventLogItemConverter(
                referenceProvider, config.timeZone(), config.skipEventsBeforeDate(), null,
                config.referenceResolutionTimeoutSec(), effectiveMapper, config.converterMetrics(),
                config.poisonPositions());
    }

    static EventLogReferenceProvider createReferenceProvider(LgfReader lgfReader) {
        Objects.requireNonNull(lgfReader, "lgfReader cannot be null");
        return new EventLogReferenceProvider() {
            @Override
            public @NotNull ReferencedObject resolveUser(int id, @NotNull CancellationToken token) {
                var ref = lgfReader.getReferencedObjectValue(ObjectType.USERS, id, token);
                return new ReferencedObject(ref.uuid(), ref.value());
            }

            @Override
            public @NotNull String resolveComputer(int id, @NotNull CancellationToken token) {
                return lgfReader.getObjectValue(ObjectType.COMPUTERS, id, token);
            }

            @Override
            public @NotNull String resolveApplication(int id, @NotNull CancellationToken token) {
                return lgfReader.getObjectValue(ObjectType.APPLICATIONS, id, token);
            }

            @Override
            public @NotNull String resolveEvent(int id, @NotNull CancellationToken token) {
                return lgfReader.getObjectValue(ObjectType.EVENTS, id, token);
            }

            @Override
            public @NotNull ReferencedObject resolveMetadata(int id, @NotNull CancellationToken token) {
                var ref = lgfReader.getReferencedObjectValue(ObjectType.METADATA, id, token);
                return new ReferencedObject(ref.uuid(), ref.value());
            }

            @Override
            public @NotNull String resolveServer(int id, @NotNull CancellationToken token) {
                return lgfReader.getObjectValue(ObjectType.SERVERS, id, token);
            }

            @Override
            public @NotNull String resolveMainPort(int id, @NotNull CancellationToken token) {
                return lgfReader.getObjectValue(ObjectType.MAIN_PORTS, id, token);
            }

            @Override
            public @NotNull String resolveAddPort(int id, @NotNull CancellationToken token) {
                return lgfReader.getObjectValue(ObjectType.ADD_PORTS, id, token);
            }

            @Override
            public ReferencedObject tryCachedUser(int id) {
                var ref = lgfReader.getReferencedObjectIfCached(ObjectType.USERS, id);
                return ref != null ? new ReferencedObject(ref.uuid(), ref.value()) : null;
            }

            @Override
            public String tryCachedComputer(int id) {
                return lgfReader.getObjectIfCached(ObjectType.COMPUTERS, id);
            }

            @Override
            public String tryCachedApplication(int id) {
                return lgfReader.getObjectIfCached(ObjectType.APPLICATIONS, id);
            }

            @Override
            public String tryCachedEvent(int id) {
                return lgfReader.getObjectIfCached(ObjectType.EVENTS, id);
            }

            @Override
            public ReferencedObject tryCachedMetadata(int id) {
                var ref = lgfReader.getReferencedObjectIfCached(ObjectType.METADATA, id);
                return ref != null ? new ReferencedObject(ref.uuid(), ref.value()) : null;
            }

            @Override
            public String tryCachedServer(int id) {
                return lgfReader.getObjectIfCached(ObjectType.SERVERS, id);
            }

            @Override
            public String tryCachedMainPort(int id) {
                return lgfReader.getObjectIfCached(ObjectType.MAIN_PORTS, id);
            }

            @Override
            public String tryCachedAddPort(int id) {
                return lgfReader.getObjectIfCached(ObjectType.ADD_PORTS, id);
            }
        };
    }

    public String getLgpPath() {
        return lgpPath;
    }

    public String getLgpFileName() {
        return lgpFileName;
    }

    @Override
    public void close() {
        dispose();
    }

    public EventLogItem readNextEventLogItem(@NotNull CancellationToken cancellationToken) {
        Objects.requireNonNull(cancellationToken, "cancellationToken cannot be null");
        long lockStartNanos = System.nanoTime();
        lock.lock();
        long lockWaitNanos = System.nanoTime() - lockStartNanos;
        if (lockWaitNanos > 1_000_000) { // > 1ms — avoid noise from uncontended locks
            parserMetrics.recordLockWait(lgpFileName, TimeUnit.NANOSECONDS.toMillis(lockWaitNanos));
        }
        try {
            if (disposedValue) {
                throw new IllegalStateException("LgpReader is disposed");
            }

            initializeStreams();

            return readEventLogItemData(cancellationToken);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Whether the stream is at a clean end: no complete node left <em>and</em> no partial one buffered.
     *
     * <p>Exists for the rotation drain in {@code EventLogFileReader}, which has to decide whether the
     * old {@code .lgp} is finished before abandoning it. A {@code null} from
     * {@link #readNextEventLogItem} does not answer that question: it also means "1C wrote half an
     * event and the rest has not arrived yet". Comparing the reader's byte position against the file
     * size does not answer it either — {@code BracketsListReader} advances its position over every
     * character it consumes, including the ones it buffers as an incomplete node, so a partially
     * written event makes position equal file size while the event is still unread. Switching files
     * on that signal discards the buffer, and nothing ever reads that event: the reader does not go
     * back, and the cursor never moved past the incomplete node either.
     *
     * <p>{@link BracketsListReader#isEndOfStream()} answers it exactly and is position-neutral (the
     * probing read is unread again, surrogate pairs included).
     *
     * @return {@code true} when nothing more is readable right now, including when the file was never
     *         opened — there is nothing to drain in that case
     * @throws LogParseException if the stream is in an error state; draining a broken reader is
     *                           pointless and must be visible rather than silently treated as EOF
     */
    public boolean isAtCleanEndOfStream() {
        lock.lock();
        try {
            if (disposedValue || bracketsReader == null) {
                return true;
            }
            return bracketsReader.isEndOfStream();
        } catch (IOException e) {
            throw new LogParseException("Failed to probe end of stream for LGP file: " + lgpPath, e);
        } finally {
            lock.unlock();
        }
    }

    public void setPosition(long position) {
        lock.lock();
        try {
            if (fileStream != null) {
                closeQuietly(bracketsReader);
                bracketsReader = null;
                closeQuietly(fileStream);
                fileStream = null;
            }

            startOffset = position;
            initializeStreams();
        } finally {
            lock.unlock();
        }
    }

    private void initializeStreams() {
        if (fileStream == null) {
            File file = lgpFilePath.toFile();
            if (!file.exists()) {
                throw new LogFileNotFoundException("Cannot find lgp file by path " + lgpPath);
            }

            long fileLength = file.length();
            if (startOffset > fileLength) {
                logger.warn("startOffset ({}) exceeds file size ({}), resetting to 0: {}",
                        startOffset, fileLength, lgpPath);
                startOffset = 0;
            }

            startFileWatcher();

            openFileStream(file, fileLength);
        }
    }

    private void openFileStream(File file, long fileLength) {
        FileInputStream newStream;
        try {
            newStream = new FileInputStream(file);
        } catch (IOException e) {
            throw new LogParseException("Failed to open LGP file: " + lgpPath, e);
        }
        try {
            if (startOffset > 0) {
                newStream.getChannel().position(startOffset);
                logger.trace("Positioned stream at offset {} for: {}", startOffset, lgpPath);
            }
            bracketsReader = new BracketsListReader(newStream);
            fileStream = newStream;
            logger.debug("Opened LGP file: {} (size: {} bytes)", lgpPath, fileLength);
        } catch (IOException e) {
            closeQuietly(newStream);
            throw new LogParseException("Failed to initialize stream for LGP file: " + lgpPath, e);
        } catch (RuntimeException e) {
            closeQuietly(newStream);
            throw e;
        }
    }

    private void startFileWatcher() {
        if (disposedValue) return;
        if (fileWatcherThread != null && fileWatcherThread.isAlive()) return;

        logger.trace("Starting file watcher for: {}", lgpPath);
        fileWatcherThread = Thread.ofVirtual()
            .name("lgp-watcher-" + lgpFileName)
            .start(this::watchFile);
    }

    private void watchFile() {
        try (WatchService watchService = FileSystems.getDefault().newWatchService()) {
            Path dir = lgpFilePath.getParent();
            if (dir == null) return;

            dir.register(watchService, StandardWatchEventKinds.ENTRY_DELETE);

            monitorFileChanges(watchService, lgpFilePath);
        } catch (InterruptedException _) {
            logger.debug("File watcher interrupted for: {}", lgpPath);
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.error("Unexpected error in file watcher for: {}", lgpPath, e);
        }
    }

    private void monitorFileChanges(WatchService watchService, Path path) throws InterruptedException {
        while (!disposedValue) {
            WatchKey key = watchService.take();
            if (isFileDeleted(key, path)) {
                dispose();
                return;
            }
            if (!key.reset()) break;
        }
    }

    private boolean isFileDeleted(WatchKey key, Path targetFile) {
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                continue;
            }
            Path changed = (Path) event.context();
            if (targetFile.getFileName().equals(changed)) {
                return true;
            }
        }
        return false;
    }

    private record ReadResult(StringBuilder data, long endPosition) {}

    private ReadResult readNextEventLogItemData() {
        StringBuilder data;
        try {
            data = bracketsReader.nextNodeAsStringBuilder();
        } catch (IOException e) {
            parserMetrics.recordParseError(lgpFileName, "read");
            throw new LogParseException("Failed to read next node from LGP file: " + lgpPath, e);
        }
        // Return absolute position
        return new ReadResult(data, startOffset + bracketsReader.getPosition());
    }

    // Cadence for the "still scanning" WARN while skipping filtered/malformed events.
    // NOT a stop condition: the loop below terminates only on a real EOF or cancellation
    // (returning null for either is the contract of EventLogReader.readNextEventLogItem).
    // Bounding by a skip count here would make null indistinguishable from EOF and cause
    // EventLogFileReader to abandon the current file's tail (silent data loss).
    private static final int SKIP_WARN_INTERVAL = 100_000;

    private EventLogItem readEventLogItemData(CancellationToken cancellationToken) {
        long prevEndPosition = startOffset + bracketsReader.getPosition();
        int skipped = 0;
        while (!cancellationToken.isCancellationRequested()) {
            long parseStart = System.currentTimeMillis();

            ReadResult result = readNextEventLogItemData();
            if (result.data() == null || result.data().isEmpty()) {
                return null;
            }

            // Defensive progress guard. A non-empty node must have advanced the stream
            // position (proven for the current BracketsListReader: a CompleteNode is only
            // produced once the closing '}' has been consumed). If it ever fails to advance,
            // surface a visible failure (-> session restart) rather than spinning forever or
            // returning null (which would be a silent EOF). Never triggers on legitimate skips.
            if (result.endPosition() <= prevEndPosition) {
                parserMetrics.recordParseError(lgpFileName, "no-progress");
                throw new LogParseException("LGP reader made no progress at position "
                        + result.endPosition() + " in file: " + lgpPath);
            }
            prevEndPosition = result.endPosition();

            BracketsNode parsedData = BracketsParser.parseBlock(result.data());
            var eventLogItem = converter.convert(parsedData, lgpFileName, result.endPosition(), lgfReader.getPosition(), cancellationToken);

            if (eventLogItem.isPresent()) {
                long durationMs = System.currentTimeMillis() - parseStart;
                parserMetrics.recordEventParsed(lgpFileName, durationMs);
                return eventLogItem.get();
            }

            parserMetrics.recordEventSkipped(lgpFileName);
            if (++skipped % SKIP_WARN_INTERVAL == 0) {
                logger.warn("Skipped {} consecutive events while scanning file: {}", skipped, lgpPath);
            }
        }
        return null;
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource != null) {
            try {
                resource.close();
            } catch (Exception e) {
                logger.warn("Failed to close resource {} during cleanup", resource.getClass().getSimpleName(), e);
            }
        }
    }

    protected void dispose() {
        lock.lock();
        try {
            if (disposedValue) return;
            logger.debug("Disposing LgpReader for: {}", lgpPath);

            if (ownsConverter) {
                closeQuietly(converter);
            }

            closeQuietly(bracketsReader);
            bracketsReader = null;

            // Double-close is safe: FileInputStream.close() is idempotent.
            // bracketsReader.close() above already closes the underlying FileInputStream,
            // but we close fileStream explicitly for clarity and null-safety.
            closeQuietly(fileStream);
            fileStream = null;

            stopFileWatcher();

            disposedValue = true;
            logger.trace("LgpReader disposed for: {}", lgpPath);
        } finally {
            lock.unlock();
        }
    }

    private void stopFileWatcher() {
        if (fileWatcherThread == null) return;

        if (fileWatcherThread != Thread.currentThread()) {
            fileWatcherThread.interrupt();
            try {
                fileWatcherThread.join(2000);
                if (fileWatcherThread.isAlive()) {
                    logger.warn("File watcher thread did not terminate in time for: {}", lgpPath);
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
        fileWatcherThread = null;
    }
}
