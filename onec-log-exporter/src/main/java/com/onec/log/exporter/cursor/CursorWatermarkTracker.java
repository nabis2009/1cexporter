package com.onec.log.exporter.cursor;

import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Gap-free cursor watermark tracker for concurrent, out-of-order batch writes.
 *
 * <p>The exporter dispatches event batches to several writer threads which finish
 * (succeed, spill, or lose) in arbitrary order. Persisting each batch's own position
 * inline would make the durable cursor reflect the <em>last batch to finish</em> rather
 * than the highest <em>contiguous</em> position handled — causing rollback (duplicates)
 * or advance-ahead (silent loss) on restart.
 *
 * <p>This tracker is a reorder buffer keyed by a monotonic <strong>dispatch sequence</strong>
 * assigned atomically when a batch is claimed from the queue (so sequence order equals
 * source {@code id} order). The watermark only advances across the contiguous prefix of
 * confirmed sequences, guaranteeing every batch below it has been durably handled.
 *
 * <p>Robust to gaps in event {@code id} (e.g. from {@code skipEventsBeforeDate} filtering):
 * contiguity is reasoned over dispatch sequence, not id arithmetic.
 *
 * <p>Each claimed sequence must be confirmed exactly once via {@link #confirm}; otherwise
 * the watermark stalls at the missing sequence. Thread-safe.
 *
 * <p>A batch may be confirmed together with the events it lost: neither the storage nor the spill
 * buffer took them. They are reported back once the watermark moves past the batch, because only
 * then are they lost — until that point a stop hands them back to the next session, which re-reads
 * them (ADR-0012). {@link #seal} ends the session's chance to move the cursor: it returns the losses
 * the watermark never reached, and every loss confirmed after it is reported as held.
 */
public final class CursorWatermarkTracker {

    private final ReentrantLock lock = new ReentrantLock();
    /** Confirmed-but-not-yet-contiguous sequences: seq -> batch end position and lost events. */
    private final TreeMap<Long, Confirmed> pending = new TreeMap<>();
    /** Next sequence whose confirmation will advance the contiguous prefix. */
    private long nextSeq;
    /** Highest position whose entire prefix is durably handled; null before any data. */
    private EventLogPosition watermark;
    /** Set by {@link #seal}: the cursor no longer moves for this session. Guarded by {@link #lock}. */
    private boolean sealed;

    /** A confirmed sequence waiting on an earlier gap. */
    private record Confirmed(EventLogPosition position, int lostEvents) {
    }

    /**
     * Result of {@link #confirm(long, EventLogPosition, int)}.
     *
     * @param watermark  the new watermark if the contiguous prefix advanced, otherwise {@code null}
     * @param passedLoss lost events of the batches the watermark has just moved past; whether they
     *                   are lost depends on whether the move reaches the durable cursor, which the
     *                   caller decides
     * @param heldLoss   lost events the cursor will not reach in this session: confirmed after
     *                   {@link #seal}
     */
    public record Advance(@Nullable EventLogPosition watermark, long passedLoss, long heldLoss) {
    }

    /**
     * @param resumePosition the position read from storage at startup (may be {@code null}
     *                       on first run); the watermark never moves below it
     */
    public CursorWatermarkTracker(EventLogPosition resumePosition) {
        this.watermark = resumePosition;
        this.nextSeq = 0L;
    }

    /**
     * Confirms that the batch dispatched with {@code seq} has been durably handled, with no events
     * lost.
     *
     * <p>The 2.8 form, kept for compatibility: the same as {@code confirm(seq, position, 0)}, reduced
     * to the watermark. The exporter confirms through {@link #confirm(long, EventLogPosition, int)}.
     *
     * @param seq      the dispatch sequence assigned when the batch was claimed
     * @param position the end position of the batch (last item)
     * @return the new watermark position if the contiguous prefix advanced, otherwise empty
     * @deprecated since 2.9.0, for removal in 3.0 — use {@link #confirm(long, EventLogPosition, int)}.
     * Mixed with it, this form silently drops losses: when its confirmation moves the watermark past
     * batches confirmed earlier with lost events, it returns the watermark alone and their
     * {@link Advance#passedLoss()} is never accounted.
     */
    @Deprecated(since = "2.9.0", forRemoval = true)
    public Optional<EventLogPosition> confirm(long seq, EventLogPosition position) {
        return Optional.ofNullable(confirm(seq, position, 0).watermark());
    }

    /**
     * Confirms that the batch dispatched with {@code seq} is done with, together with the events it
     * lost on the way.
     *
     * @param seq        the dispatch sequence assigned when the batch was claimed
     * @param position   the end position of the batch (last item)
     * @param lostEvents events of the batch that neither the storage nor the spill buffer took;
     *                   {@code 0} for a delivered batch
     * @return the advance, with the losses the watermark has just moved past or that it never will
     */
    public Advance confirm(long seq, EventLogPosition position, int lostEvents) {
        Objects.requireNonNull(position, "position must not be null");
        int lost = Math.max(0, lostEvents);
        lock.lock();
        try {
            if (seq < nextSeq) {
                // Late or duplicate confirmation for an already-consumed sequence: the watermark is
                // already past it.
                return sealed ? new Advance(null, 0L, lost) : new Advance(null, lost, 0L);
            }
            // After seal() the cursor does not move again in this session, so the loss is held — the
            // next session re-reads the batch. The watermark itself still advances, for diagnostics.
            pending.put(seq, new Confirmed(position, sealed ? 0 : lost));

            EventLogPosition advanced = null;
            long passedLoss = 0L;
            while (!pending.isEmpty() && pending.firstKey() == nextSeq) {
                Confirmed passed = pending.remove(nextSeq);
                advanced = passed.position();
                passedLoss += passed.lostEvents();
                nextSeq++;
            }
            if (advanced != null) {
                watermark = advanced;
            }
            return new Advance(advanced, passedLoss, sealed ? lost : 0L);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Ends the session's chance to move the cursor: returns the lost events of confirmed batches the
     * watermark has not reached, and from now on reports every loss confirmed as held.
     *
     * <p>Each lost event is reported exactly once — by the confirmation that moves the watermark past
     * it, or here. Idempotent: a second call returns {@code 0}.
     *
     * @return lost events the cursor did not reach in this session
     */
    public long seal() {
        lock.lock();
        try {
            sealed = true;
            long held = 0L;
            for (Map.Entry<Long, Confirmed> entry : pending.entrySet()) {
                Confirmed confirmed = entry.getValue();
                if (confirmed.lostEvents() > 0) {
                    held += confirmed.lostEvents();
                    entry.setValue(new Confirmed(confirmed.position(), 0));
                }
            }
            return held;
        } finally {
            lock.unlock();
        }
    }

    /** Returns the current contiguous watermark, or {@code null} if none yet. */
    public EventLogPosition currentWatermark() {
        lock.lock();
        try {
            return watermark;
        } finally {
            lock.unlock();
        }
    }

    /** Number of confirmed sequences still waiting on an earlier gap (for diagnostics/tests). */
    public int pendingCount() {
        lock.lock();
        try {
            return pending.size();
        } finally {
            lock.unlock();
        }
    }
}
