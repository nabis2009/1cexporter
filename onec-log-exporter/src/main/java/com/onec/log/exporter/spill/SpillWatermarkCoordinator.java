package com.onec.log.exporter.spill;

import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bridges spilled batches to the exporter's gap-free cursor watermark so the durable cursor never
 * advances past data that is only on the local (unreplicated) spill disk.
 *
 * <p>See {@code docs/design/spill-rpo.md}. Registration is two-phase, because the two facts needed
 * to hold the cursor are produced in different places:
 * <ol>
 *   <li><b>commit-notify</b> — {@link DiskSpillWriter} reports the <em>path</em> through
 *       {@link SpillCommitListener}, just before the file becomes visible to the replay service;</li>
 *   <li><b>bind</b> — the exporter reports the batch's <em>dispatch sequence</em> via
 *       {@link #register}, once the spill has unwound back through the decorator.</li>
 * </ol>
 * Only after bind is the sequence held back; before it, the entry merely marks the path as belonging
 * to this session. When the replay service delivers the file in between, {@link #register} confirms
 * the sequence immediately instead of holding a stale entry that the next reconcile would charge as a
 * loss — the defect this design exists to remove (issue #24, W-3a).
 *
 * <p><b>{@link #reconcileEvicted} deliberately touches only {@link Held} entries.</b> It decides by
 * the <em>absence</em> of a file from a directory snapshot, and absence carries no happens-before:
 * the snapshot can be taken after commit-notify but before the file is moved into place, while the
 * writer is still waiting on its write lock. Charging a not-yet-bound entry as evicted there would
 * re-introduce exactly the false loss this class removes, only with a narrower window.
 *
 * <p>Thread-safe: {@link #register} runs on exporter writer threads, {@link #onReplayed},
 * {@link #onQuarantined}, {@link #reconcileEvicted} and
 * {@link #purgeExpired} on the replay thread; state is a
 * {@link ConcurrentHashMap} and the supplied callbacks ({@code advanceWatermark} → tracker/persister,
 * {@code recordLoss} → metrics) are themselves thread-safe. Callbacks are invoked <em>outside</em> the
 * {@code compute} lambdas on purpose: running them inside would hold a map bin lock across the cursor
 * persister.
 */
public final class SpillWatermarkCoordinator {

    private static final Logger log = LoggerFactory.getLogger(SpillWatermarkCoordinator.class);

    /**
     * How long an entry with no dispatch sequence may linger before it is dropped.
     *
     * <p>Such entries exist only in the {@code ABANDONED} path: {@code EventLogExporter.finishBatch}
     * returns before reaching the coordinator, so a batch that spilled anyway never gets its bind and
     * would otherwise sit here for the life of the process.
     *
     * <p>Dropping a {@link Committing} entry is safe as a property: the file is on disk, and a bind
     * arriving later simply creates an ordinary {@link Held}. Dropping a {@link Resolved} entry is
     * safe only as a <em>condition</em>: the file is already gone, so a late bind would create a
     * {@link Held} over a missing file and the next reconcile would charge it as a loss. That cannot
     * happen today because {@code register} runs in the {@code finally} of the same
     * {@code processBatch} call that produced the spill — microseconds, not minutes. <b>If
     * {@code finishBatch} ever becomes asynchronous, the {@link Resolved} branch of the purge must
     * go.</b>
     */
    static final long UNBOUND_TTL_NANOS = TimeUnit.MINUTES.toNanos(10);

    /**
     * Confirms a dispatch {@code seq} + end position to the watermark, with the events the batch lost.
     * Primitive-specialized (unlike a {@code BiConsumer<Long, EventLogPosition>}) to avoid boxing the
     * sequence per replayed batch and the nullable-unboxing it would imply on the {@code Long}
     * parameter.
     *
     * <p>A loss rides the confirmation rather than being recorded beside it: the batch is lost only
     * once the cursor moves past it, and only the watermark knows when that is (ADR-0012).
     */
    @FunctionalInterface
    public interface WatermarkConfirmer {
        /**
         * @param seq        the batch's dispatch sequence
         * @param position   the batch's end position
         * @param lostEvents events of the batch that will never reach the storage; {@code 0} for a
         *                   delivered or released batch
         */
        void confirm(long seq, EventLogPosition position, int lostEvents);
    }

    /** State of one spill file within this session. */
    private sealed interface Entry {
        long createdNanos();
    }

    /** File is being committed by this session; no dispatch sequence bound yet. */
    private record Committing(long createdNanos) implements Entry {
    }

    /** Sequence bound and held back: the cursor stalls here until replay or eviction resolves it. */
    private record Held(long seq, EventLogPosition position, int itemCount, long createdNanos)
            implements Entry {
    }

    /** File was delivered by replay before the sequence was bound; the bind will confirm it. */
    private record Resolved(long createdNanos) implements Entry {
    }

    private final Map<Path, Entry> entries = new ConcurrentHashMap<>();
    private final WatermarkConfirmer advanceWatermark;
    private final IntConsumer recordLoss;
    private final LongSupplier nanoTime;

    /**
     * @param advanceWatermark confirms a dispatch sequence + position to the watermark (tracker/persister),
     *                         with the events of a batch evicted without replay
     * @param recordLoss       records lost events of deleted files whose cursor was already released
     *                         ({@link #chargeLoss})
     */
    public SpillWatermarkCoordinator(WatermarkConfirmer advanceWatermark,
                                     IntConsumer recordLoss) {
        this(advanceWatermark, recordLoss, System::nanoTime);
    }

    /** Test seam: lets the TTL purge be driven by a fake clock. */
    SpillWatermarkCoordinator(WatermarkConfirmer advanceWatermark,
                              IntConsumer recordLoss,
                              LongSupplier nanoTime) {
        this.advanceWatermark = Objects.requireNonNull(advanceWatermark, "advanceWatermark must not be null");
        this.recordLoss = Objects.requireNonNull(recordLoss, "recordLoss must not be null");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime must not be null");
    }

    /** Listener handed to {@link DiskSpillWriter} so commits are claimed before the file is visible. */
    SpillCommitListener commitListener() {
        return new SpillCommitListener() {
            @Override
            public void onSpillCommitting(Path spillFile) {
                entries.putIfAbsent(spillFile, new Committing(nanoTime.getAsLong()));
            }

            @Override
            public void onSpillAborted(Path spillFile) {
                // Only drop our own unbound claim: a bind may already have replaced it.
                entries.computeIfPresent(spillFile, (p, e) -> e instanceof Committing ? null : e);
            }
        };
    }

    /**
     * Binds the dispatch {@code seq} of a spilled batch to {@code spillFile} (held back).
     *
     * <p>If the file was already delivered by replay, the sequence is confirmed here and now, with no
     * loss recorded — the data is in the backend.
     */
    public void register(@Nullable Path spillFile, long seq, EventLogPosition position, int itemCount) {
        if (spillFile == null) {
            return;
        }
        boolean[] alreadyDelivered = {false};
        entries.compute(spillFile, (p, e) -> {
            if (e instanceof Resolved) {
                alreadyDelivered[0] = true;
                return null;
            }
            return new Held(seq, position, itemCount, nanoTime.getAsLong());
        });
        if (alreadyDelivered[0]) {
            advanceWatermark.confirm(seq, position, 0);
        }
    }

    /**
     * Confirms the sequence of a successfully replayed file to the watermark.
     *
     * <p>If the sequence is not bound yet, the delivery is remembered so the upcoming
     * {@link #register} confirms it directly. A file this session never committed — one left over
     * from a previous process — is ignored: the cursor was never advanced past it, so there is
     * nothing to confirm.
     */
    public void onReplayed(@Nullable Path spillFile) {
        if (spillFile == null) {
            return;
        }
        settle(spillFile);
    }

    /**
     * Takes a file that left the buffer out of the watermark's way: a bound entry is confirmed and
     * removed, an unbound one is left {@link Resolved} for the bind to confirm.
     *
     * @return the entry as it was before, or {@code null} for a file this session never committed
     */
    private @Nullable Entry settle(Path spillFile) {
        Entry[] before = {null};
        entries.computeIfPresent(spillFile, (p, e) -> {
            before[0] = e;
            return switch (e) {
                case Held _ -> null;
                case Committing c -> new Resolved(c.createdNanos());
                case Resolved r -> r;
            };
        });
        if (before[0] instanceof Held h) {
            advanceWatermark.confirm(h.seq(), h.position(), 0);
        }
        return before[0];
    }

    /**
     * Whether this session committed {@code spillFile} — that is, whether sending it to quarantine
     * releases a cursor this session holds. Asked before the move, so the file can be named for it
     * ({@code DiskSpillWriter.RELEASED_MARKER}); the answer cannot change in between, because entries
     * leave the map only on the replay thread that is asking.
     *
     * @param spillFile the file's path in the buffer
     * @return true for a file this session committed and has not yet seen replayed
     */
    public boolean holds(@Nullable Path spillFile) {
        if (spillFile == null) {
            return false;
        }
        Entry entry = entries.get(spillFile);
        return entry instanceof Held || entry instanceof Committing;
    }

    /**
     * Releases the cursor held by a file that replay has just sent to quarantine (ADR-0008).
     *
     * <p>Called after the move succeeded. Confirms like {@link #onReplayed}, but the data is not in the
     * backend — it is in quarantine, where it may still be brought back or age out; that loss is
     * accounted from the file's name, not here, because it usually comes in a later session. The
     * caller learns how many events to count as quarantined: none for a file this session does not
     * hold, whose cursor was never this session's to release.
     *
     * <p>A {@link Committing} entry is left {@link Resolved}: the bind that follows confirms the
     * sequence, exactly as after a replay. That needs a quarantine within the microseconds between
     * commit and bind, which the threshold of several counted failures rules out in practice.
     *
     * @param spillFile the file's path in the buffer, as committed
     * @param itemCount events the file holds, for a not-yet-bound entry
     * @return events to count as quarantined
     */
    public int onQuarantined(Path spillFile, int itemCount) {
        return switch (settle(spillFile)) {
            case Held h -> h.itemCount();
            case Committing _ -> itemCount;
            case Resolved _ -> 0;
            case null -> 0;
        };
    }

    /**
     * Charges {@code events} as lost to this session's exporter, without touching the watermark.
     *
     * <p>For deleted files whose move to quarantine released the cursor — by TTL in quarantine, or by
     * TTL or eviction after the operator returned them to the buffer. The cursor was released on the
     * way in, possibly by another session, so there is nothing left to confirm — only the loss to
     * account (ADR-0008).
     *
     * @param events events lost; nothing is recorded for {@code 0} or less
     */
    public void chargeLoss(int events) {
        if (events > 0) {
            recordLoss.accept(events);
        }
    }

    /**
     * Age of the oldest batch holding the cursor back, in nanoseconds; {@code 0} when none does.
     *
     * <p>Counted from the bind, which follows the spill by microseconds. Only {@link Held}: an unbound
     * entry holds nothing yet, and a file left by a previous session is not this one's to hold.
     *
     * @return age of the oldest held batch, or {@code 0}
     */
    public long oldestHeldAgeNanos() {
        long now = nanoTime.getAsLong();
        long oldest = Long.MAX_VALUE;
        for (Entry entry : entries.values()) {
            if (entry instanceof Held h) {
                oldest = Math.min(oldest, h.createdNanos());
            }
        }
        return oldest == Long.MAX_VALUE ? 0L : Math.max(0L, now - oldest);
    }

    /**
     * Lists the spill files currently on disk. Called by {@link #reconcileEvicted} at the right moment.
     *
     * <p>Package-private, like {@link #reconcileEvicted} itself: the reconcile path is driven only by
     * {@code SpillReplayService}, which lives in this package, while {@code EventLogExporter} — the one
     * caller from outside — uses {@link #register} alone. {@code onec-log-exporter} is published as an
     * artifact, so an interface exported here would be someone's compile dependency tomorrow, and
     * un-publishing it costs more than not publishing it now. Same rule that took {@code
     * DiskSpillWriter.CleanupResult.NONE} back to package-private.
     */
    @FunctionalInterface
    interface AliveFilesSupplier {
        Set<Path> list() throws IOException;
    }

    /**
     * Reconciles bound entries against the files still present on disk. A held file that is gone was
     * evicted (TTL/size) — its data will never reach the storage; confirm it with its events as lost so
     * the cursor does not freeze permanently. They count as lost once the watermark moves past them.
     *
     * <p>Unbound entries are skipped by design — see the class javadoc.
     *
     * <p><b>The listing is taken through a supplier rather than passed in, so that the order cannot be
     * got wrong at the call site.</b> Which entries count as bound must be decided <em>before</em> the
     * directory is listed, not after: an entry that was {@link Committing} when the listing was taken
     * and became {@link Held} a moment later is bound now, but its file was legitimately invisible then
     * — the writer had not yet moved it into place. Deciding afterwards charges it as an eviction while
     * the file is alive on disk, which is the same false {@code events.lost} plus premature cursor
     * confirmation this class exists to prevent, only with a narrower window.
     *
     * <p>Hence the pre-listing snapshot and the identity check below: an entry is removed only if it is
     * still the very instance that was observed as bound. Reference equality, not {@code equals} — two
     * distinct {@link Held} records could compare equal while representing different observations.
     *
     * @param aliveFiles supplies the spill files currently on disk
     * @throws IOException if the listing fails
     */
    void reconcileEvicted(AliveFilesSupplier aliveFiles) throws IOException {
        Map<Path, Held> bound = new HashMap<>();
        entries.forEach((path, entry) -> {
            if (entry instanceof Held h) {
                bound.put(path, h);
            }
        });
        if (bound.isEmpty()) {
            return;
        }

        Set<Path> alive = aliveFiles.list();

        List<Held> evicted = new ArrayList<>();
        bound.forEach((path, observed) -> {
            if (alive.contains(path)) {
                return;
            }
            boolean[] removed = {false};
            entries.computeIfPresent(path, (p, current) -> {
                if (current == observed) {
                    removed[0] = true;
                    return null;
                }
                return current;
            });
            if (removed[0]) {
                evicted.add(observed);
            }
        });
        for (Held h : evicted) {
            advanceWatermark.confirm(h.seq(), h.position(), h.itemCount());
        }
    }

    /**
     * Drops entries that never got a dispatch sequence and are older than {@link #UNBOUND_TTL_NANOS}.
     *
     * <p>Neither confirms nor records a loss: an unbound entry has no sequence, so there is nothing to
     * resolve. Must be called independently of the directory listing — it needs no file set, and
     * folding it into the reconcile path would skip it exactly when listing keeps failing, which is
     * when such entries accumulate.
     */
    void purgeExpired() {
        long now = nanoTime.getAsLong();
        int[] purged = {0};
        for (Path path : Set.copyOf(entries.keySet())) {
            entries.computeIfPresent(path, (p, e) -> {
                if (!(e instanceof Held) && now - e.createdNanos() > UNBOUND_TTL_NANOS) {
                    purged[0]++;
                    return null;
                }
                return e;
            });
        }
        if (purged[0] > 0) {
            log.warn("Dropped {} spill entr(ies) that never received a dispatch sequence within {} min"
                            + " — batches abandoned during shutdown look like this.",
                    purged[0], TimeUnit.NANOSECONDS.toMinutes(UNBOUND_TTL_NANOS));
        }
    }

    /** Number of spilled-but-not-yet-resolved batches holding the cursor (for diagnostics / stall detection). */
    public int pendingCount() {
        return (int) entries.values().stream().filter(Held.class::isInstance).count();
    }

    /**
     * Number of entries with no dispatch sequence bound yet (diagnostics).
     *
     * <p>Counted in one pass. Subtracting two independent traversals of a concurrent map could return a
     * negative number if a {@link Held} entry appeared in between — and a gauge reading {@code -1} looks
     * like a broken metric, not like a small race.
     */
    public int unboundCount() {
        return (int) entries.values().stream().filter(e -> !(e instanceof Held)).count();
    }

    /** True when the coordinator tracks nothing at all — bound or not. */
    public boolean isEmpty() {
        return entries.isEmpty();
    }
}
