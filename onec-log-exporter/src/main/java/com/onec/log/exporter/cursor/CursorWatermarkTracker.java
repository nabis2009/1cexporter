package com.onec.log.exporter.cursor;

import com.onec.log.model.EventLogPosition;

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
 */
public final class CursorWatermarkTracker {

    private final ReentrantLock lock = new ReentrantLock();
    /** Confirmed-but-not-yet-contiguous sequences: seq -> batch end position. */
    private final TreeMap<Long, EventLogPosition> pending = new TreeMap<>();
    /** Next sequence whose confirmation will advance the contiguous prefix. */
    private long nextSeq;
    /** Highest position whose entire prefix is durably handled; null before any data. */
    private EventLogPosition watermark;

    /**
     * @param resumePosition the position read from storage at startup (may be {@code null}
     *                       on first run); the watermark never moves below it
     */
    public CursorWatermarkTracker(EventLogPosition resumePosition) {
        this.watermark = resumePosition;
        this.nextSeq = 0L;
    }

    /**
     * Confirms that the batch dispatched with {@code seq} has been durably handled.
     *
     * @param seq      the dispatch sequence assigned when the batch was claimed
     * @param position the end position of the batch (last item)
     * @return the new watermark position if the contiguous prefix advanced, otherwise empty
     */
    public Optional<EventLogPosition> confirm(long seq, EventLogPosition position) {
        Objects.requireNonNull(position, "position must not be null");
        lock.lock();
        try {
            if (seq < nextSeq) {
                // Late or duplicate confirmation for an already-consumed sequence.
                return Optional.empty();
            }
            pending.put(seq, position);

            EventLogPosition advanced = null;
            while (!pending.isEmpty() && pending.firstKey() == nextSeq) {
                advanced = pending.remove(nextSeq);
                nextSeq++;
            }
            if (advanced != null) {
                watermark = advanced;
                return Optional.of(advanced);
            }
            return Optional.empty();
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
