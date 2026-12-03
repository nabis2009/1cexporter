package com.onec.log.parser.reader;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.BracketsNode;
import com.onec.log.model.ObjectType;
import com.onec.log.parser.BracketsListReader;
import com.onec.log.parser.OversizedNodeException;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.locks.StampedLock;

public class LgfReader implements Closeable {

    private static final Logger logger = LoggerFactory.getLogger(LgfReader.class);
    private static final String CANCELLATION_TOKEN_NULL_MSG = "cancellationToken cannot be null";

    /** Default maximum entries per {@code .lgf} cache ({@code objects} and {@code referencedObjects}). */
    public static final int DEFAULT_CACHE_MAX_SIZE = 10_000;

    /** Default expire-after-write TTL for cached {@code .lgf} references. */
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofHours(1);

    /**
     * How long a reference the full read did not find is remembered. Until then a lookup for it only reads on
     * from the current position — that finds what is appended later — instead of rereading the whole file under
     * the write lock for every event that carries it. Short, because a replaced {@code .lgf} is found only by a
     * full read: its numbering is its own.
     */
    static final Duration MISSING_REFERENCE_TTL = Duration.ofSeconds(60);

    private BracketsListReader bracketsReader;
    private volatile boolean disposedValue;
    private InputStream fileStream;
    private final String lgfPath;
    private final Path lgfFilePath;
    private final int cacheMaxSize;
    private final Duration cacheTtl;
    private final StampedLock lock = new StampedLock();

    // Tuple equivalent for Dictionary key: (ObjectType, int)
    private record ObjectKey(ObjectType type, int number) {}

    // Tuple equivalent for Referenced Object Value: (string, string) -> Value, Uuid
    public record ReferencedObjectValue(String value, String uuid) {}

    private final Cache<ObjectKey, String> objects;
    private final Cache<ObjectKey, ReferencedObjectValue> referencedObjects;
    /**
     * References the full read did not find, each for {@link #MISSING_REFERENCE_TTL}; at most {@code maxSize} of
     * them, like the caches above — past that the least recent is forgotten early and costs a full read again.
     */
    private final Cache<ObjectKey, Boolean> recentlyMissed;
    /**
     * References already reported missing in a WARN, so that each is reported once. Bounded by {@code maxSize}
     * too: past that many distinct missing references the least recent is forgotten and reported again.
     */
    private final Cache<ObjectKey, Boolean> reportedMissing;
    private final ParserMetrics parserMetrics;

    public LgfReader(String lgfPath) {
        this(lgfPath, DEFAULT_CACHE_MAX_SIZE, DEFAULT_CACHE_TTL);
    }

    public LgfReader(String lgfPath, int maxSize, Duration ttl) {
        this(lgfPath, maxSize, ttl, null);
    }

    /**
     * Creates a reader for {@code 1Cv8.lgf} with bounded expire-after-write reference caches.
     *
     * <p>The reference caches intentionally use {@code expireAfterWrite} rather than
     * {@code expireAfterAccess}: 1C may replace {@code 1Cv8.lgf} (e.g. log reduction) with fresh
     * reference numbering, and a replaced file is only picked up on a full read. With
     * {@code expireAfterAccess}, hot references would never expire until restart; with
     * {@code expireAfterWrite}, staleness is bounded by {@code ttl}, while operators of large
     * stable bases can raise {@code maxSize} and {@code ttl} via {@code onec.log.parser.*} (#158).
     *
     * @param lgfPath       path to {@code 1Cv8.lgf}
     * @param maxSize       maximum entries in each cache ({@code objects}, {@code referencedObjects},
     *                      and missing-reference trackers); must be positive
     * @param ttl           expire-after-write duration for cached references; must be positive
     * @param parserMetrics optional parser metrics
     */
    public LgfReader(String lgfPath, int maxSize, Duration ttl, ParserMetrics parserMetrics) {
        this(lgfPath, maxSize, ttl, parserMetrics, Ticker.systemTicker());
    }

    /**
     * @param ticker the clock for cache expiration and missing-reference memory, for tests
     */
    LgfReader(String lgfPath, int maxSize, Duration ttl, ParserMetrics parserMetrics, Ticker ticker) {
        this.lgfPath = Objects.requireNonNull(lgfPath, "lgfPath cannot be null");
        this.lgfFilePath = Path.of(lgfPath);
        Objects.requireNonNull(ttl, "ttl cannot be null");
        if (maxSize <= 0) {
            throw new IllegalArgumentException("maxSize must be positive, got: " + maxSize);
        }
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive, got: " + ttl);
        }
        Objects.requireNonNull(ticker, "ticker cannot be null");
        this.cacheMaxSize = maxSize;
        this.cacheTtl = ttl;
        this.parserMetrics = parserMetrics != null ? parserMetrics : ParserMetrics.NOOP;
        this.objects = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(ttl)
                .ticker(ticker)
                .recordStats()
                .build();
        this.referencedObjects = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(ttl)
                .ticker(ticker)
                .recordStats()
                .build();
        this.recentlyMissed = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(MISSING_REFERENCE_TTL)
                .ticker(ticker)
                .build();
        this.reportedMissing = Caffeine.newBuilder()
                .maximumSize(maxSize)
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

    /** Configured maximum entries per reference cache ({@code objects}, {@code referencedObjects}). */
    public int getCacheMaxSize() {
        return cacheMaxSize;
    }

    /** Configured expire-after-write TTL for cached references. */
    public Duration getCacheTtl() {
        return cacheTtl;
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
        } catch (OversizedNodeException e) {
            // Data loss, not a transport error, kept apart from reason="read" as in LgpReader. The .lgf tail
            // that never closes is the same on every read: the session fails on the exception below, and each
            // following one reaches this node and fails again, until the .lgf is fixed (ADR-0017).
            parserMetrics.recordDataDropped(lgfPath, e.getDroppedChars());
            parserMetrics.recordParseError(lgfPath, "oversized");
            logger.warn("Discarded {} buffered characters in file {} at position {}: a single node "
                            + "exceeded the pending-data limit. Each following session will reach "
                            + "this same node and fail again — see the data-dropped runbook.",
                    e.getDroppedChars(), lgfPath, bracketsReader.getPosition());
            throw new LogParseException("Oversized node in LGF file: " + lgfPath, e);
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

            logger.trace("Cache miss for object: {}:{}, reading", objectType, number);
            String result = findInFile(key, objects, cancellationToken);
            return result != null ? result : "";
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

            logger.trace("Cache miss for referenced object: {}:{}, reading", objectType, number);
            ReferencedObjectValue result = findInFile(key, referencedObjects, cancellationToken);
            return result != null ? result : EMPTY_REFERENCED_OBJECT;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /**
     * Reads the {@code .lgf} for {@code key}, after a cache miss and under the write lock, and returns what
     * {@code cache} holds for it then: {@code null} if the file does not have the reference, or if the read left
     * early on a cancellation.
     *
     * <p>Reads on from the current position first, then, if the reference is not there, the whole file from
     * the start — unless a full read already missed it within {@link #MISSING_REFERENCE_TTL}. A reference the
     * full read did not find is a miss: counted on every lookup, reported in a WARN once per reference — as long
     * as {@link #reportedMissing} remembers it (#152).
     * A read cut short by a cancellation is not a miss and does not start a full read: the caller does not use
     * its answer (#148).
     */
    private <V> @Nullable V findInFile(ObjectKey key, Cache<ObjectKey, V> cache, CancellationToken cancellationToken) {
        readTill(key.type(), key.number(), 0, cancellationToken);
        V result = cache.getIfPresent(key);
        if (result != null || cancellationToken.isCancellationRequested()) {
            return result;
        }
        if (recentlyMissed.getIfPresent(key) == null) {
            logger.trace("Object not found reading on: {}:{}, full rescan", key.type(), key.number());
            closeStreams();
            readTill(key.type(), key.number(), 0, cancellationToken);
            result = cache.getIfPresent(key);
            if (result != null || cancellationToken.isCancellationRequested()) {
                return result;
            }
            recentlyMissed.put(key, Boolean.TRUE);
        }
        parserMetrics.recordReferenceMissing(lgfPath, key.type());
        if (reportedMissing.asMap().putIfAbsent(key, Boolean.TRUE) == null) {
            logger.warn("Reference {} {} is not in {}: the events that carry it are written with an empty value. "
                            + "Logged for the first such event, not for every one; each is counted in "
                            + "onec_log_parser_references_missing_total",
                    key.type(), key.number(), lgfPath);
        }
        return null;
    }

    private void initializeStreams() {
        if (fileStream != null) {
            return;
        }
        File file = lgfFilePath.toFile();
        if (!file.exists()) {
            throw new LogFileNotFoundException("Cannot find \"1Cv8.lgf\" at path: " + lgfPath, lgfFilePath);
        }

        try {
            fileStream = createInitializedStream(lgfFilePath, file.length());
        } catch (IOException e) {
            throw new LogParseException("Failed to initialize stream for LGF file: " + lgfPath, e);
        }
    }

    /**
     * Открывает {@code .lgf} через {@link Files#newInputStream} вместо {@code FileInputStream} и голого
     * {@code FileChannel.open}: на Windows NIO открывает файл с {@code FILE_SHARE_DELETE} (словарь ссылок не
     * блокирует удаление или переименование файла, #163), а внутренний канал помечен непрерываемым
     * ({@code setUninterruptible}), поэтому прерывание одного потока разрешения ссылок не закрывает общий
     * дескриптор с {@code ClosedByInterruptException}.
     */
    private InputStream createInitializedStream(Path path, long fileLength) throws IOException {
        InputStream stream = Files.newInputStream(path, StandardOpenOption.READ);
        try {
            bracketsReader = new BracketsListReader(stream);
            logger.debug("Opened LGF file: {} (size: {} bytes)", lgfPath, fileLength);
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
            recentlyMissed.invalidateAll();
            reportedMissing.invalidateAll();
            closeStreams();
            disposedValue = true;
            logger.trace("LgfReader disposed for: {}", lgfPath);
        } finally {
            lock.unlockWrite(stamp);
        }
    }
}
