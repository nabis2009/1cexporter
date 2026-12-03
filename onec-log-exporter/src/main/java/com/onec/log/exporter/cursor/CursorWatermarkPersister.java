package com.onec.log.exporter.cursor;

import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryStrategy;
import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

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
 *   <li><strong>Monotonicity:</strong> the ids handed to {@link EventLogPositionWriter} are
 *       strictly increasing, which is exactly what that interface requires of its caller. This
 *       class is that caller, and it upholds the guarantee by construction rather than by asking
 *       callers to invoke {@link #offer} in order — they cannot: {@code EventLogExporter} confirms
 *       the watermark and offers it in two separate critical sections, from N writer threads plus
 *       the spill replay thread, so offers do arrive out of order.</li>
 *   <li><strong>Bounded save:</strong> each save attempt is limited by {@code saveTimeout}.</li>
 *   <li><strong>Retry of the last value:</strong> a failed save keeps the watermark pending and
 *       is retried after {@code retryDelay} (or as soon as a newer watermark arrives), so the
 *       final position of an archive run is not lost until {@link #close}.</li>
 *   <li><strong>Rate-limited logging:</strong> repeated save failures log WARN at most once per
 *       {@code warnInterval} (DEBUG otherwise), preventing log floods while the storage is down
 *       and batches keep spilling.</li>
 *   <li><strong>Every failed attempt is counted:</strong> {@code onec.log.cursor.failures} is
 *       incremented once per failed save <em>attempt</em>, retries included — not once per lost
 *       watermark. With the logs rate-limited the counter is the only source of scale while the
 *       storage is down, and a steady per-attempt increment is what {@code rate()} needs. A failed
 *       attempt is one the storage reports with an exception; what kills the worker is not counted
 *       (see below).</li>
 * </ul>
 *
 * <p>{@link #close} makes one final bounded attempt to persist a still-pending watermark and
 * then stops the worker. A watermark that ultimately cannot be persisted only means re-reading
 * already-handled events after restart (duplicates), never loss: the watermark is gap-free by
 * construction, so an older durable cursor is always safe.
 *
 * <p><strong>Death.</strong> The worker leaving its loop other than by {@link #close} is the
 * persister's death, whatever ended it: an {@link Error} the save throws or reports through its
 * future, a failure of the logger or of the metrics, an interrupt. Nothing interrupts the worker on
 * close, which only waits for it, so an interrupt comes from code running on this thread. A dead
 * persister accepts no new watermark — {@link #offer} answers as after close — and tells
 * {@code onDeath}; {@code EventLogExporter} fails the session on it, as on a writer thread's death
 * (ADR-0015, GitLab #138). Before, the worker died with a trace in {@code System.err} only, and
 * {@link #offer} kept accepting watermarks nobody would save. The death is not a failed attempt:
 * {@code onec.log.cursor.failures} reads as "the cursor storage fails", and an {@code Error} is a
 * fault of the code or its environment. An {@code Error} a storage wrapped in an exception of its
 * own is that storage's failed attempt, as in a write (GitLab #129).
 *
 * <p>The worker runs in the export context of the thread that created the persister — the
 * session's — as the writer threads do: its lines name the infobase, and
 * {@link MdcContextManager#currentContext} answers on it.
 */
public final class CursorWatermarkPersister implements AutoCloseable {

    private final EventLogPositionWriter positionWriter;
    private final String destination;
    private final @Nullable ExportMetrics metrics;
    private final Logger logger;
    private final Duration saveTimeout;
    private final Duration retryDelay;
    private final long warnIntervalNanos;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition hasWork = lock.newCondition();
    /** Newest watermark not yet persisted; guarded by {@link #lock}. */
    private EventLogPosition pending;
    /**
     * Whether {@link #offer} accepts new watermarks. Cleared by {@link #close}, after which the worker
     * makes its final attempt and leaves, or by the worker's death. Guarded by {@link #lock}.
     */
    private boolean accepting = true;
    /**
     * Highest id ever accepted by {@link #offer} — pending, in flight, or already persisted.
     * Guarded by {@link #lock}.
     *
     * <p>Deliberately not {@link #lastPersistedId}: that one is assigned only after the save
     * completes, and the save runs outside the lock. Between {@code claimNext} clearing
     * {@code pending} and {@code persist} assigning {@code lastPersistedId} there would otherwise
     * be no lock-visible trace of the id in flight, so a stale offer would find a stale
     * {@code lastPersistedId} and no {@code pending}, be accepted, and land after a newer
     * watermark — rolling the durable cursor backwards (GitLab #48).
     *
     * <p>Comparing by {@code EventLogPosition#getId()} is safe across {@code .lgp} rotation: the
     * id is a synthetic per-session counter, not a field of the log. It is seeded once from the
     * resume position and incremented per item; neither rotation nor file switching resets it.
     */
    private long acceptedId = Long.MIN_VALUE;
    /** Highest durably persisted id; written by the worker only. */
    private volatile long lastPersistedId = Long.MIN_VALUE;
    /** Worker-only state for WARN rate limiting. */
    private long lastWarnNanos;

    /** Told, on the worker thread, why the worker died; see the class description. */
    private final Consumer<? super Throwable> onDeath;

    private final Thread worker;

    /**
     * Creates a persister without metrics whose death is only logged. Kept for callers that have no
     * registry and no session to fail (tests); production wiring goes through the eight-argument
     * overload.
     */
    public CursorWatermarkPersister(EventLogPositionWriter positionWriter,
                                    String destination,
                                    Duration saveTimeout,
                                    Duration retryDelay,
                                    Duration warnInterval,
                                    Logger logger) {
        this(positionWriter, destination, saveTimeout, retryDelay, warnInterval, logger, null);
    }

    /**
     * Creates a persister whose death is only logged: ERROR with the stack trace, since there is no
     * session to fail. The parameters are those of the eight-argument overload.
     */
    public CursorWatermarkPersister(EventLogPositionWriter positionWriter,
                                    String destination,
                                    Duration saveTimeout,
                                    Duration retryDelay,
                                    Duration warnInterval,
                                    Logger logger,
                                    @Nullable ExportMetrics metrics) {
        this(positionWriter, destination, saveTimeout, retryDelay, warnInterval, logger, metrics,
                cause -> loggerOrDefault(logger).error("Cursor watermark persister for {} stopped; "
                        + "watermarks are no longer persisted", destination, cause));
    }

    /**
     * @param metrics receives {@code onec.log.cursor.failures} per failed save attempt, tagged
     *                with {@code destination}; {@code null} disables counting. The tag set is
     *                {@code destination} only — this class does not know the exporter name, and
     *                the documented contract of the metric has never promised one.
     * @param onDeath told, on the worker thread, why the worker died: the {@code Error} — the one
     *                the save threw or reported, not its wrapper —, the failure that escaped, or the
     *                {@code InterruptedException}. Called at most once, after {@link #offer} has
     *                stopped accepting; it may be called after {@link #close}, when the final
     *                attempt dies.
     */
    public CursorWatermarkPersister(EventLogPositionWriter positionWriter,
                                    String destination,
                                    Duration saveTimeout,
                                    Duration retryDelay,
                                    Duration warnInterval,
                                    Logger logger,
                                    @Nullable ExportMetrics metrics,
                                    Consumer<? super Throwable> onDeath) {
        this.positionWriter = Objects.requireNonNull(positionWriter, "positionWriter must not be null");
        this.destination = Objects.requireNonNull(destination, "destination must not be null");
        this.metrics = metrics;
        this.saveTimeout = Objects.requireNonNull(saveTimeout, "saveTimeout must not be null");
        this.retryDelay = Objects.requireNonNull(retryDelay, "retryDelay must not be null");
        this.warnIntervalNanos = Objects.requireNonNull(warnInterval, "warnInterval must not be null").toNanos();
        this.logger = loggerOrDefault(logger);
        this.onDeath = Objects.requireNonNull(onDeath, "onDeath must not be null");
        this.lastWarnNanos = System.nanoTime() - warnIntervalNanos; // first failure warns immediately
        ExportContext context = MdcContextManager.currentContext();
        Runnable work = context != null ? () -> MdcContextManager.runWithContext(context, this::run) : this::run;
        this.worker = Thread.ofVirtual()
                .name("cursor-watermark-persister-" + destination)
                .start(work);
    }

    private static Logger loggerOrDefault(@Nullable Logger logger) {
        return logger != null ? logger : LoggerFactory.getLogger(CursorWatermarkPersister.class);
    }

    /**
     * Hands a new watermark to the persister. Never blocks on storage I/O. Stale values (not newer
     * than the highest watermark ever accepted — pending, in flight, or persisted) are ignored.
     *
     * <p>Dropping them loses nothing: {@code CursorWatermarkTracker#confirm} returns the position
     * of the contiguous confirmed prefix, which is monotone by construction, so a lower value
     * arriving later is always already subsumed.
     *
     * @param position the advanced watermark
     * @return {@code true} when a watermark at or beyond {@code position} was accepted — this one, or
     *         a newer one before it, even if {@link #close} has begun or the worker has died since:
     *         writer threads may offer out of order, and a stale value arriving after close is still
     *         covered. {@code false} when {@link #close} has begun or the worker has died and nothing
     *         accepted covers it: it will not reach the durable cursor in this session.
     */
    public boolean offer(EventLogPosition position) {
        Objects.requireNonNull(position, "position must not be null");
        lock.lock();
        try {
            // Covered first: a stale value is covered whether or not close has begun since. The
            // accepting check still precedes the assignment below, so a post-close offer never moves
            // acceptedId.
            if (position.getId() <= acceptedId) {
                return true;
            }
            if (!accepting) {
                return false;
            }
            // A separate "is it newer than pending?" check would be redundant: pending is only ever
            // set from here (id == acceptedId) or restored by recordSaveResult (id <= acceptedId),
            // so acceptedId >= pending.getId() always holds and this id already exceeds both.
            acceptedId = position.getId();
            pending = position;
            hasWork.signal();
            return true;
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
     * Idempotent, and returns at once if the worker has died. Waits for the worker no longer than
     * {@code saveTimeout} plus a small slack.
     */
    @Override
    public void close() {
        lock.lock();
        try {
            if (!accepting) {
                return;
            }
            accepting = false;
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

    /**
     * The worker. Any exit from the loop but the one {@link #close} asks for is the persister's death
     * (see the class description).
     */
    private void run() {
        try {
            runLoop();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            died(e);
        } catch (Throwable e) { // NOSONAR java:S1181 - any exit but close is the persister's death
            died(e);
        }
    }

    private void died(Throwable cause) {
        lock.lock();
        try {
            accepting = false; // offer() turns away what it has not accepted yet, as after close
        } finally {
            lock.unlock();
        }
        onDeath.accept(cause);
    }

    private void runLoop() throws InterruptedException {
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
     * watermark. Returns a {@link Claim} signalling termination when closed with nothing left or when
     * the single post-close attempt is exhausted. While the worker loops, only {@link #close} clears
     * {@link #accepting}: a death ends the loop first.
     *
     * @throws InterruptedException if the worker is interrupted — never by close, so it dies of it
     */
    private Claim claimNext(boolean retryBackoff, boolean postCloseAttemptUsed) throws InterruptedException {
        lock.lock();
        try {
            if (retryBackoff && pending != null && accepting) {
                // Failed save: wait out the backoff, but wake early for a newer offer (its id
                // exceeds the one we are backing off on) or for close. Spurious wakeups simply
                // re-wait the remaining slice — harmless. Only this worker clears pending, so it
                // stays non-null here; a newer offer can only raise its id.
                long backoffId = pending.getId();
                long remaining = retryDelay.toNanos();
                while (remaining > 0 && accepting && pending.getId() == backoffId) {
                    remaining = hasWork.awaitNanos(remaining);
                }
            }
            while (pending == null && accepting) {
                hasWork.await();
            }
            if (pending == null) {
                return new Claim(null, true, postCloseAttemptUsed); // closed with nothing left
            }
            if (!accepting) {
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
            return !accepting && saved && pending == null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * One save attempt: {@code true} if it persisted, {@code false} if the storage reported a failure —
     * any exception, a checked one the save throws without declaring it included. An
     * {@code InterruptedException} and an {@code Error} — thrown, or reported by the future — are not
     * failed attempts: they leave, and the worker dies of them.
     */
    private boolean persist(EventLogPosition position) throws InterruptedException {
        try {
            positionWriter.saveEventLogPositionAsync(position)
                    .get(saveTimeout.toMillis(), TimeUnit.MILLISECONDS);
            lastPersistedId = position.getId();
            return true;
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            Error reported = RetryStrategy.reportedError(e);
            if (reported != null) {
                throw reported;
            }
            // Counted before logging so a logger failure cannot swallow the metric. Covers the
            // failed future, a synchronous throw and TimeoutException from get(saveTimeout).
            if (metrics != null) {
                metrics.recordCursorFailure(destination);
            }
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
