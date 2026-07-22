package com.onec.log.exporter.cursor;

import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.model.EventLogPosition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single-flight, latest-value-wins persister for the gap-free cursor watermark.
 *
 * <p>Consumer threads hand each advanced watermark to {@link #offer}; a dedicated
 * virtual-thread worker persists it via {@link EventLogPositionWriter}. Properties:
 *
 * <ul>
 *   <li><strong>Non-blocking offer:</strong> consumers never wait on cursor I/O — a slow or
 *       hung storage cannot stall the write pipeline.</li>
 *   <li><strong>Coalescing:</strong> only the newest pending watermark is kept; intermediate
 *       values arriving while a save is in flight are skipped (persisting the latest gap-free
 *       watermark subsumes all earlier ones).</li>
 *   <li><strong>Bounded save:</strong> each save attempt is limited by {@code saveTimeout}.</li>
 *   <li><strong>Retry of the last value:</strong> a failed save keeps the watermark pending and
 *       is retried after {@code retryDelay} (or as soon as a newer watermark arrives), so the
 *       final position of an archive run is not lost until {@link #close}.</li>
 *   <li><strong>Rate-limited logging:</strong> repeated save failures log WARN at most once per
 *       {@code warnInterval} (DEBUG otherwise), preventing log floods while the storage is down
 *       and batches keep spilling.</li>
 * </ul>
 *
 * <p>{@link #close} makes one final bounded attempt to persist a still-pending watermark and
 * then stops the worker. A watermark that ultimately cannot be persisted only means re-reading
 * already-handled events after restart (duplicates), never loss: the watermark is gap-free by
 * construction, so an older durable cursor is always safe.
 */
public final class CursorWatermarkPersister implements AutoCloseable {

    private final EventLogPositionWriter positionWriter;
    private final String destination;
    private final Logger logger;
    private final Duration saveTimeout;
    private final Duration retryDelay;
    private final long warnIntervalNanos;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition hasWork = lock.newCondition();
    /** Newest watermark not yet persisted; guarded by {@link #lock}. */
    private EventLogPosition pending;
    /** Guarded by {@link #lock}. */
    private boolean closed;
    /** Highest durably persisted id; written by the worker only. */
    private volatile long lastPersistedId = Long.MIN_VALUE;
    /** Worker-only state for WARN rate limiting. */
    private long lastWarnNanos;

    private final Thread worker;

    public CursorWatermarkPersister(EventLogPositionWriter positionWriter,
                                    String destination,
                                    Duration saveTimeout,
                                    Duration retryDelay,
                                    Duration warnInterval,
                                    Logger logger) {
        this.positionWriter = Objects.requireNonNull(positionWriter, "positionWriter must not be null");
        this.destination = Objects.requireNonNull(destination, "destination must not be null");
        this.saveTimeout = Objects.requireNonNull(saveTimeout, "saveTimeout must not be null");
        this.retryDelay = Objects.requireNonNull(retryDelay, "retryDelay must not be null");
        this.warnIntervalNanos = Objects.requireNonNull(warnInterval, "warnInterval must not be null").toNanos();
        this.logger = logger != null ? logger : LoggerFactory.getLogger(CursorWatermarkPersister.class);
        this.lastWarnNanos = System.nanoTime() - warnIntervalNanos; // first failure warns immediately
        this.worker = Thread.ofVirtual()
                .name("cursor-watermark-persister-" + destination)
                .start(this::runLoop);
    }

    /**
     * Hands a new watermark to the persister. Never blocks on storage I/O. Stale values
     * (not newer than the pending or already-persisted watermark) are ignored.
     */
    public void offer(EventLogPosition position) {
        Objects.requireNonNull(position, "position must not be null");
        lock.lock();
        try {
            if (closed || position.getId() <= lastPersistedId) {
                return;
            }
            if (pending == null || position.getId() > pending.getId()) {
                pending = position;
                hasWork.signal();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Highest id confirmed durably persisted (for diagnostics/tests). */
    public long lastPersistedId() {
        return lastPersistedId;
    }

    /**
     * Attempts one final bounded save of a still-pending watermark, then stops the worker.
     * Idempotent. Waits for the worker no longer than {@code saveTimeout} plus a small slack.
     */
    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            hasWork.signal();
        } finally {
            lock.unlock();
        }
        try {
            worker.join(saveTimeout.plusSeconds(5).toMillis());
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (worker.isAlive()) {
            logger.warn("Cursor watermark persister for {} did not stop in time; "
                    + "the last watermark may not be persisted (duplicates on restart, no loss)", destination);
        }
    }

    /** Outcome of one critical section: the watermark to persist, whether to stop, and carried state. */
    private record Claim(EventLogPosition toSave, boolean terminate, boolean postCloseAttemptUsed) {}

    private void runLoop() {
        boolean retryBackoff = false;
        boolean postCloseAttemptUsed = false;
        while (true) {
            Claim claim = claimNext(retryBackoff, postCloseAttemptUsed);
            postCloseAttemptUsed = claim.postCloseAttemptUsed();
            if (claim.terminate()) {
                return;
            }
            EventLogPosition toSave = claim.toSave();

            boolean saved = persist(toSave);
            retryBackoff = !saved;
            if (recordSaveResult(toSave, saved)) {
                return;
            }
        }
    }

    /**
     * Under the lock: waits for work (with backoff after a failed save), then claims the pending
     * watermark. Returns a {@link Claim} signalling termination when closed with nothing left, when
     * the single post-close attempt is exhausted, or on interruption.
     */
    private Claim claimNext(boolean retryBackoff, boolean postCloseAttemptUsed) {
        lock.lock();
        try {
            if (retryBackoff && pending != null && !closed) {
                // Failed save: wait out the backoff, but wake early for a newer offer (its id
                // exceeds the one we are backing off on) or for close. Spurious wakeups simply
                // re-wait the remaining slice — harmless. Only this worker clears pending, so it
                // stays non-null here; a newer offer can only raise its id.
                long backoffId = pending.getId();
                long remaining = retryDelay.toNanos();
                while (remaining > 0 && !closed && pending.getId() == backoffId) {
                    remaining = hasWork.awaitNanos(remaining);
                }
            }
            while (pending == null && !closed) {
                hasWork.await();
            }
            if (pending == null) {
                return new Claim(null, true, postCloseAttemptUsed); // closed with nothing left
            }
            if (closed) {
                // Exactly one bounded attempt for a watermark still pending at close time,
                // regardless of whether earlier (pre-close) attempts already failed.
                if (postCloseAttemptUsed) {
                    logger.warn("Could not persist final cursor watermark at id {} for {}; "
                                    + "restart will re-read from the previous cursor (duplicates, no loss)",
                            pending.getId(), destination);
                    return new Claim(null, true, true);
                }
                postCloseAttemptUsed = true;
            }
            EventLogPosition toSave = pending;
            pending = null;
            return new Claim(toSave, false, postCloseAttemptUsed);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return new Claim(null, true, postCloseAttemptUsed);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Under the lock: re-queues the watermark for retry on failure (unless a newer one arrived) and
     * reports whether the loop should terminate (closed and fully drained).
     */
    private boolean recordSaveResult(EventLogPosition toSave, boolean saved) {
        lock.lock();
        try {
            if (!saved && (pending == null || pending.getId() < toSave.getId())) {
                pending = toSave; // keep for retry unless a newer watermark arrived meanwhile
            }
            return closed && saved && pending == null;
        } finally {
            lock.unlock();
        }
    }

    private boolean persist(EventLogPosition position) {
        try {
            positionWriter.saveEventLogPositionAsync(position)
                    .get(saveTimeout.toMillis(), TimeUnit.MILLISECONDS);
            lastPersistedId = position.getId();
            return true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            logFailureRateLimited(position, e);
            return false;
        }
    }

    private void logFailureRateLimited(EventLogPosition position, Exception e) {
        long now = System.nanoTime();
        if (now - lastWarnNanos >= warnIntervalNanos) {
            lastWarnNanos = now;
            logger.warn("Failed to persist cursor watermark at id {} for {} (will retry): {}",
                    position.getId(), destination, e.getMessage());
        } else if (logger.isDebugEnabled()) {
            logger.debug("Failed to persist cursor watermark at id {} for {} (will retry)",
                    position.getId(), destination, e);
        }
    }
}
