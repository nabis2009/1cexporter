package com.onec.log.parser.reader;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.BracketsNode;
import com.onec.log.model.ObjectType;
import com.onec.log.parser.BracketsListReader;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.locks.StampedLock;

public class LgfReader implements Closeable {

    private static final Logger logger = LoggerFactory.getLogger(LgfReader.class);
    private static final String CANCELLATION_TOKEN_NULL_MSG = "cancellationToken cannot be null";

    private BracketsListReader bracketsReader;
    private volatile boolean disposedValue;
    private FileInputStream fileStream;
    private final String lgfPath;
    private final StampedLock lock = new StampedLock();

    // Tuple equivalent for Dictionary key: (ObjectType, int)
    private record ObjectKey(ObjectType type, int number) {}

    // Tuple equivalent for Referenced Object Value: (string, string) -> Value, Uuid
    public record ReferencedObjectValue(String value, String uuid) {}

    private final Cache<ObjectKey, String> objects;
    private final Cache<ObjectKey, ReferencedObjectValue> referencedObjects;
    private final ParserMetrics parserMetrics;

    public LgfReader(String lgfPath) {
        this(lgfPath, 10_000, Duration.ofHours(1));
    }

    public LgfReader(String lgfPath, int maxSize, Duration ttl) {
        this(lgfPath, maxSize, ttl, null);
    }

    public LgfReader(String lgfPath, int maxSize, Duration ttl, ParserMetrics parserMetrics) {
        this.lgfPath = Objects.requireNonNull(lgfPath, "lgfPath cannot be null");
        Objects.requireNonNull(ttl, "ttl cannot be null");
        if (maxSize < 0) {
            throw new IllegalArgumentException("maxSize cannot be negative");
        }
        this.parserMetrics = parserMetrics != null ? parserMetrics : ParserMetrics.NOOP;
        this.objects = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(ttl)
                .recordStats()
                .build();
        this.referencedObjects = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(ttl)
                .recordStats()
                .build();

        this.parserMetrics.registerCacheGauges(
                lgfPath,
                () -> {
                    CacheStats objStats = objects.stats();
                    CacheStats refStats = referencedObjects.stats();
                    long totalRequests = objStats.requestCount() + refStats.requestCount();
                    long totalHits = objStats.hitCount() + refStats.hitCount();
                    return totalRequests > 0 ? (double) totalHits / totalRequests : 0.0;
                },
                () -> objects.estimatedSize() + referencedObjects.estimatedSize(),
                () -> {
                    CacheStats objStats = objects.stats();
                    CacheStats refStats = referencedObjects.stats();
                    return objStats.evictionCount() + refStats.evictionCount();
                }
        );
    }

    /**
     * Returns cached object value without acquiring any lock or reading from file.
     * Returns {@code null} on cache miss (caller should fall back to full resolution).
     */
    public @Nullable String getObjectIfCached(@NotNull ObjectType objectType, int number) {
        if (number <= 0) return "";
        return objects.getIfPresent(new ObjectKey(objectType, number));
    }

    /**
     * Returns cached referenced object value without acquiring any lock or reading from file.
     * Returns {@code null} on cache miss (caller should fall back to full resolution).
     */
    public @Nullable ReferencedObjectValue getReferencedObjectIfCached(@NotNull ObjectType objectType, int number) {
        if (number <= 0) return EMPTY_REFERENCED_OBJECT;
        return referencedObjects.getIfPresent(new ObjectKey(objectType, number));
    }

    /**
     * Returns cache statistics for simple objects (non-referenced).
     *
     * @return cache statistics with hit/miss counts, eviction counts, etc.
     */
    public CacheStats getObjectsCacheStats() {
        return objects.stats();
    }

    @Override
    public void close() {
        dispose();
    }

    private void readTill(ObjectType objectType, int number, long position, CancellationToken cancellationToken) {
        initializeStreams();

        try {
            while (!bracketsReader.isEndOfStream() && !cancellationToken.isCancellationRequested()) {
                if (processNextNode(objectType, number, position)) {
                    break;
                }
            }
        } catch (IOException e) {
            parserMetrics.recordParseError(lgfPath, "io");
            throw new LogParseException("I/O error while reading LGF file: " + lgfPath, e);
        }
    }

    private boolean processNextNode(ObjectType targetType, int targetNumber, long targetPosition) {
        BracketsNode itemData;
        try {
            itemData = bracketsReader.nextNode();
        } catch (IOException e) {
            parserMetrics.recordParseError(lgfPath, "read");
            throw new LogParseException("Failed to read next node from LGF file: " + lgfPath, e);
        }

        if (itemData == null) {
            return true;
        }

        int typeInt = itemData.get(0).asInt().orElse(-1);
        if (typeInt < 0) {
            return false;
        }
        ObjectType currentType = ObjectType.fromInt(typeInt);

        if (currentType == ObjectType.UNKNOWN) {
            return false;
        }

        int currentNumber = cacheObject(currentType, itemData);

        return shouldStop(targetType, targetNumber, targetPosition, currentType, currentNumber);
    }

    private int cacheObject(ObjectType type, BracketsNode itemData) {
        if (type == ObjectType.USERS || type == ObjectType.METADATA) {
            if (itemData.getCount() < 4) {
                logger.warn("Skipping malformed referenced object node: expected at least 4 children, got {}", itemData.getCount());
                return -1;
            }
            int number = itemData.get(3).asInt().orElse(-1);
            if (number < 0) {
                return -1;
            }
            ObjectKey key = new ObjectKey(type, number);
            ReferencedObjectValue value = new ReferencedObjectValue(itemData.get(2).asString(), itemData.get(1).asString());
            referencedObjects.put(key, value);
            return number;
        }

        if (itemData.getCount() < 3) {
            logger.warn("Skipping malformed object node: expected at least 3 children, got {}", itemData.getCount());
            return -1;
        }
        int number = itemData.get(2).asInt().orElse(-1);
        if (number < 0) {
            return -1;
        }
        ObjectKey key = new ObjectKey(type, number);
        String value = itemData.get(1).asString();
        objects.put(key, value != null ? value : "");
        return number;
    }

    private boolean shouldStop(ObjectType targetType, int targetNumber, long targetPosition, ObjectType currentType, int currentNumber) {
        if (targetType == ObjectType.NONE) {
            return getPositionUnsafe() >= targetPosition;
        }
        return currentType == targetType && currentNumber == targetNumber;
    }

    public @NotNull String getObjectValue(@NotNull ObjectType objectType, int number, @NotNull CancellationToken cancellationToken) {
        Objects.requireNonNull(objectType, "objectType cannot be null");
        Objects.requireNonNull(cancellationToken, CANCELLATION_TOKEN_NULL_MSG);

        if (number <= 0) {
            return "";
        }

        ObjectKey key = new ObjectKey(objectType, number);

        long optimisticStamp = lock.tryOptimisticRead();
        String cached = objects.getIfPresent(key);
        if (cached != null && lock.validate(optimisticStamp)) {
            logger.trace("Cache hit for object: {}:{}", objectType, number);
            return cached;
        }

        long stamp = lock.writeLock();
        try {
            checkNotDisposed();

            cached = objects.getIfPresent(key);
            if (cached != null) {
                logger.trace("Cache hit (after lock) for object: {}:{}", objectType, number);
                return cached;
            }

            logger.trace("Cache miss for object: {}:{}, reading incrementally", objectType, number);
            readTill(objectType, number, 0, cancellationToken);
            String result = objects.getIfPresent(key);
            if (result != null) {
                return result;
            }

            logger.trace("Object not found incrementally: {}:{}, full rescan", objectType, number);
            closeStreams();
            readTill(objectType, number, 0, cancellationToken);
            result = objects.getIfPresent(key);
            if (result == null) {
                logger.debug("Object not found after rescan: {}:{}", objectType, number);
                return "";
            }
            return result;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    private static final ReferencedObjectValue EMPTY_REFERENCED_OBJECT = new ReferencedObjectValue("", "");

    public @NotNull ReferencedObjectValue getReferencedObjectValue(@NotNull ObjectType objectType, int number, @NotNull CancellationToken cancellationToken) {
        Objects.requireNonNull(objectType, "objectType cannot be null");
        Objects.requireNonNull(cancellationToken, CANCELLATION_TOKEN_NULL_MSG);

        if (number <= 0) {
            return EMPTY_REFERENCED_OBJECT;
        }

        ObjectKey key = new ObjectKey(objectType, number);

        long optimisticStamp = lock.tryOptimisticRead();
        ReferencedObjectValue cached = referencedObjects.getIfPresent(key);
        if (cached != null && lock.validate(optimisticStamp)) {
            logger.trace("Cache hit for referenced object: {}:{}", objectType, number);
            return cached;
        }

        long stamp = lock.writeLock();
        try {
            checkNotDisposed();

            cached = referencedObjects.getIfPresent(key);
            if (cached != null) {
                logger.trace("Cache hit (after lock) for referenced object: {}:{}", objectType, number);
                return cached;
            }

            logger.trace("Cache miss for referenced object: {}:{}, reading incrementally", objectType, number);
            readTill(objectType, number, 0, cancellationToken);
            ReferencedObjectValue result = referencedObjects.getIfPresent(key);
            if (result != null) {
                return result;
            }

            logger.trace("Referenced object not found incrementally: {}:{}, full rescan", objectType, number);
            closeStreams();
            readTill(objectType, number, 0, cancellationToken);
            result = referencedObjects.getIfPresent(key);
            if (result == null) {
                logger.debug("Referenced object not found after rescan: {}:{}", objectType, number);
                return EMPTY_REFERENCED_OBJECT;
            }
            return result;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    private void initializeStreams() {
        if (fileStream != null) {
            return;
        }
        File file = new File(lgfPath);
        if (!file.exists()) {
            throw new LogFileNotFoundException("Cannot find \"1Cv8.lgf\" at path: " + lgfPath);
        }

        try {
            fileStream = createInitializedStream(file);
        } catch (IOException e) {
            throw new LogParseException("Failed to initialize stream for LGF file: " + lgfPath, e);
        }
    }

    private FileInputStream createInitializedStream(File file) throws IOException {
        FileInputStream stream = new FileInputStream(file);
        try {
            bracketsReader = new BracketsListReader(stream);
            logger.debug("Opened LGF file: {} (size: {} bytes)", lgfPath, file.length());
            return stream;
        } catch (Exception e) {
            try {
                stream.close();
            } catch (IOException closeEx) {
                e.addSuppressed(closeEx);
            }
            if (e instanceof IOException ioe) {
                throw ioe;
            }
            throw new IOException("Failed to create brackets reader", e);
        }
    }

    private void closeStreams() {
        if (bracketsReader != null) {
            try {
                bracketsReader.close();
            } catch (Exception e) {
                logger.debug("Error closing bracketsReader for: {}", lgfPath, e);
            }
            bracketsReader = null;
        }
        if (fileStream != null) {
            try {
                fileStream.close();
            } catch (IOException e) {
                logger.debug("Error closing fileStream for: {}", lgfPath, e);
            }
            fileStream = null;
        }
    }

    public void setPosition(long position, @NotNull CancellationToken cancellationToken) {
        Objects.requireNonNull(cancellationToken, CANCELLATION_TOKEN_NULL_MSG);
        long stamp = lock.writeLock();
        try {
            checkNotDisposed();
            if (fileStream != null && getPositionUnsafe() > position) {
                closeStreams();
            }
            readTill(ObjectType.NONE, 0, position, cancellationToken);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public long getPosition() {
        long stamp = lock.readLock();
        try {
            if (fileStream == null) {
                long writeStamp = lock.tryConvertToWriteLock(stamp);
                if (writeStamp == 0L) {
                    lock.unlockRead(stamp);
                    writeStamp = lock.writeLock();
                }
                stamp = writeStamp;
                checkNotDisposed();
                if (fileStream == null) {
                    initializeStreams();
                }
            }
            return bracketsReader.getPosition();
        } finally {
            lock.unlock(stamp);
        }
    }

    private long getPositionUnsafe() {
        initializeStreams();
        return bracketsReader.getPosition();
    }

    private void checkNotDisposed() {
        if (disposedValue) {
            throw new IllegalStateException("LgfReader is disposed");
        }
    }

    private void dispose() {
        long stamp = lock.writeLock();
        try {
            if (disposedValue) {
                return;
            }
            logger.debug("Disposing LgfReader for: {}", lgfPath);
            objects.invalidateAll();
            referencedObjects.invalidateAll();
            closeStreams();
            disposedValue = true;
            logger.trace("LgfReader disposed for: {}", lgfPath);
        } finally {
            lock.unlockWrite(stamp);
        }
    }
}
