package com.onec.log.exporter.cursor;

import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SuppressWarnings("removal") // drives the deprecated-for-removal 2.8 confirm(seq, position) (removed in the 3.0 sweep)
class CursorWatermarkTrackerTest {

    private static EventLogPosition pos(long id) {
        return new EventLogPosition("file.lgp", id * 10, id, id);
    }

    @Test
    void inOrderConfirmAdvancesEachStep() {
        var tracker = new CursorWatermarkTracker(null);

        assertEquals(1L, tracker.confirm(0, pos(1)).orElseThrow().getId());
        assertEquals(2L, tracker.confirm(1, pos(2)).orElseThrow().getId());
        assertEquals(3L, tracker.confirm(2, pos(3)).orElseThrow().getId());
        assertEquals(0, tracker.pendingCount());
    }

    @Test
    void outOfOrderConfirmHoldsWatermarkUntilGapFills() {
        var tracker = new CursorWatermarkTracker(null);

        // seq 1 and 2 finish before seq 0 — watermark must NOT advance (would skip seq 0).
        assertTrue(tracker.confirm(1, pos(20)).isEmpty());
        assertTrue(tracker.confirm(2, pos(30)).isEmpty());
        assertEquals(2, tracker.pendingCount());
        assertNull(tracker.currentWatermark());

        // gap fills — watermark jumps straight to the furthest contiguous position.
        Optional<EventLogPosition> advanced = tracker.confirm(0, pos(10));
        assertEquals(30L, advanced.orElseThrow().getId());
        assertEquals(0, tracker.pendingCount());
    }

    @Test
    void interleavedGapBlocksAdvanceBeyondInFlight() {
        var tracker = new CursorWatermarkTracker(null);

        // Batches 0 and 2 done, batch 1 still in flight.
        assertEquals(10L, tracker.confirm(0, pos(10)).orElseThrow().getId());
        assertTrue(tracker.confirm(2, pos(30)).isEmpty());
        // Must stay at 10 — persisting 30 would silently skip batch 1.
        assertEquals(10L, tracker.currentWatermark().getId());

        assertEquals(30L, tracker.confirm(1, pos(20)).orElseThrow().getId());
    }

    @Test
    void resumePositionIsInitialWatermark() {
        var tracker = new CursorWatermarkTracker(pos(100));
        assertEquals(100L, tracker.currentWatermark().getId());
    }

    @Test
    void lateDuplicateConfirmIsIgnored() {
        var tracker = new CursorWatermarkTracker(null);
        assertEquals(1L, tracker.confirm(0, pos(1)).orElseThrow().getId());
        // Re-confirming an already-consumed sequence must not move or corrupt the watermark.
        assertTrue(tracker.confirm(0, pos(1)).isEmpty());
        assertEquals(1L, tracker.currentWatermark().getId());
    }

    @Test
    void toleratesIdGapsFromFiltering() {
        var tracker = new CursorWatermarkTracker(null);
        // Non-contiguous ids (filtered events) — contiguity is by sequence, not id.
        assertEquals(5L, tracker.confirm(0, pos(5)).orElseThrow().getId());
        assertEquals(100L, tracker.confirm(1, pos(100)).orElseThrow().getId());
        assertEquals(7000L, tracker.confirm(2, pos(7000)).orElseThrow().getId());
    }

    @Test
    void concurrentConfirmsNeverAdvancePastAnUnconfirmedSequence() throws Exception {
        final int batches = 2000;
        final int threads = 8;
        var tracker = new CursorWatermarkTracker(null);

        // Each "batch" seq maps to a monotonically increasing position id.
        var work = new ConcurrentLinkedQueue<Long>();
        for (long s = 0; s < batches; s++) {
            work.add(s);
        }

        // Record, for every advance, that it never exceeds the highest contiguous confirmed seq.
        var confirmed = new java.util.concurrent.ConcurrentHashMap<Long, Boolean>();
        var maxWatermarkId = new AtomicLong(-1);
        var violation = new AtomicLong(-1);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    Long seq;
                    while ((seq = work.poll()) != null) {
                        confirmed.put(seq, Boolean.TRUE);
                        Optional<EventLogPosition> adv = tracker.confirm(seq, pos(seq + 1));
                        if (adv.isPresent()) {
                            long wmId = adv.get().getId(); // == watermarkSeq + 1
                            maxWatermarkId.accumulateAndGet(wmId, Math::max);
                            // Every sequence strictly below the watermark seq must be confirmed.
                            long wmSeq = wmId - 1;
                            for (long s = 0; s <= wmSeq; s++) {
                                if (!confirmed.containsKey(s)) {
                                    violation.set(s);
                                }
                            }
                        }
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "workers did not finish");
        pool.shutdownNow();

        assertEquals(-1L, violation.get(),
                "watermark advanced past an unconfirmed sequence: " + violation.get());
        // All batches confirmed contiguously => final watermark is the last position.
        assertEquals((long) batches, tracker.currentWatermark().getId());
        assertEquals(0, tracker.pendingCount());
    }

    @Test
    void confirmReturnsFurthestContiguousNotEveryStep() {
        var tracker = new CursorWatermarkTracker(null);
        // Pre-load out-of-order confirmations.
        for (long s = 1; s < 5; s++) {
            assertTrue(tracker.confirm(s, pos((s + 1) * 10)).isEmpty());
        }
        // Filling seq 0 should jump straight to seq 4's position in one advance.
        EventLogPosition advanced = tracker.confirm(0, pos(10)).orElseThrow();
        assertEquals(50L, advanced.getId());
        assertEquals(0, tracker.pendingCount());
    }

    // --- Property-based invariants (fixed seeds → reproducible) -------------------------------

    /**
     * For many random confirmation orders of sequences {@code 0..N-1}, after every single confirm the
     * watermark must equal the position of the longest contiguous confirmed prefix — never less, never
     * overtaking a gap. This is the order-independent gap-free invariant at the heart of RPO=0 under
     * concurrent, out-of-order writer completion.
     */
    @Test
    void watermarkAlwaysEqualsContiguousPrefixForRandomOrders() {
        final int n = 200;
        final Random rnd = new Random(20250624L);
        for (int trial = 0; trial < 50; trial++) {
            var tracker = new CursorWatermarkTracker(null);
            var order = new ArrayList<Long>(n);
            for (long s = 0; s < n; s++) {
                order.add(s);
            }
            Collections.shuffle(order, rnd);

            var confirmed = new HashSet<Long>();
            for (long seq : order) {
                tracker.confirm(seq, pos(seq + 1));
                confirmed.add(seq);
                long prefix = contiguousPrefixLength(confirmed);
                EventLogPosition wm = tracker.currentWatermark();
                if (prefix == 0) {
                    assertNull(wm, "watermark must stay null until seq 0 is confirmed (trial " + trial + ")");
                } else {
                    assertEquals(prefix, wm.getId(),
                            "watermark must equal contiguous prefix length (trial " + trial + ")");
                }
            }
            assertEquals((long) n, tracker.currentWatermark().getId());
            assertEquals(0, tracker.pendingCount());
        }
    }

    /**
     * A single un-confirmed sequence (a held/spilled batch) must freeze the watermark just below it
     * regardless of how many later sequences confirm; releasing it then jumps the watermark to the end.
     * Mirrors the RPO contract: one spilled batch holds the cursor until it is replayed.
     */
    @Test
    void singleHeldSequenceFreezesWatermarkUntilReleased() {
        final int n = 100;
        final Random rnd = new Random(424242L);
        for (int trial = 0; trial < 30; trial++) {
            int hole = rnd.nextInt(n);
            var tracker = new CursorWatermarkTracker(null);
            var order = new ArrayList<Long>(n);
            for (long s = 0; s < n; s++) {
                if (s != hole) {
                    order.add(s);
                }
            }
            Collections.shuffle(order, rnd);
            for (long seq : order) {
                tracker.confirm(seq, pos(seq + 1));
            }
            // Everything except `hole` is confirmed: the watermark sits at the prefix below the hole.
            EventLogPosition held = tracker.currentWatermark();
            if (hole == 0) {
                assertNull(held, "hole at seq 0 must keep watermark null (trial " + trial + ")");
            } else {
                assertEquals((long) hole, held.getId(),
                        "watermark must freeze just below the held seq (trial " + trial + ")");
            }
            // Release the held sequence — watermark must jump straight to the final position.
            EventLogPosition advanced = tracker.confirm(hole, pos(hole + 1)).orElseThrow();
            assertEquals((long) n, advanced.getId(),
                    "releasing the hole advances to the end (trial " + trial + ")");
            assertEquals(0, tracker.pendingCount());
        }
    }

    /** Length of the contiguous prefix 0,1,2,... present in {@code confirmed}. */
    private static long contiguousPrefixLength(Set<Long> confirmed) {
        long len = 0;
        while (confirmed.contains(len)) {
            len++;
        }
        return len;
    }

    // --- losses ride the confirmation (GitLab #126, ADR-0012) ------------------------------------

    @Test
    void lossIsReportedOnlyWhenTheWatermarkMovesPastIt() {
        var tracker = new CursorWatermarkTracker(null);

        var held = tracker.confirm(1, pos(2), 5);
        assertNull(held.watermark());
        assertEquals(0L, held.passedLoss(), "seq 0 still holds the cursor: not lost yet");

        var passed = tracker.confirm(0, pos(1), 0);
        assertEquals(2L, passed.watermark().getId());
        assertEquals(5L, passed.passedLoss(), "the watermark moved past seq 1: now it is lost");
        assertEquals(0L, passed.heldLoss());
    }

    @Test
    void sealReturnsTheLossTheWatermarkNeverReachedOnce() {
        var tracker = new CursorWatermarkTracker(null);
        tracker.confirm(1, pos(2), 5);
        tracker.confirm(2, pos(3), 3);

        assertEquals(8L, tracker.seal());
        assertEquals(0L, tracker.seal(), "idempotent: each lost event is reported once");

        var late = tracker.confirm(0, pos(1), 0);
        assertEquals(3L, late.watermark().getId(), "the watermark still advances, for diagnostics");
        assertEquals(0L, late.passedLoss(), "already reported by seal()");
    }

    @Test
    void lossConfirmedAfterSealIsHeldEvenWhenTheWatermarkMoves() {
        var tracker = new CursorWatermarkTracker(null);
        tracker.seal();

        var advance = tracker.confirm(0, pos(1), 4);

        assertEquals(1L, advance.watermark().getId());
        assertEquals(0L, advance.passedLoss());
        assertEquals(4L, advance.heldLoss(), "nothing moves the cursor after seal()");
    }

    @Test
    void lateDuplicateLossIsReportedAsPassed() {
        var tracker = new CursorWatermarkTracker(null);
        tracker.confirm(0, pos(1), 0);

        var late = tracker.confirm(0, pos(1), 2);

        assertNull(late.watermark());
        assertEquals(2L, late.passedLoss(), "the watermark is already past it");
    }

    /**
     * Exactly once, whatever the order: every lost event comes back either as passed or as held —
     * through a confirmation or through {@code seal()} — never twice and never not at all.
     */
    @Test
    void everyLostEventIsReportedExactlyOnceForRandomOrdersAndSeals() {
        Random random = new Random(126);
        for (int round = 0; round < 500; round++) {
            int n = 1 + random.nextInt(30);
            List<Long> order = new ArrayList<>();
            for (long seq = 0; seq < n; seq++) {
                order.add(seq);
            }
            Collections.shuffle(order, random);
            int sealAt = random.nextInt(n + 1);

            var tracker = new CursorWatermarkTracker(null);
            long expected = 0;
            long reported = 0;
            for (int i = 0; i < n; i++) {
                if (i == sealAt) {
                    reported += tracker.seal();
                }
                long seq = order.get(i);
                int lost = random.nextInt(3) == 0 ? 1 + random.nextInt(9) : 0;
                expected += lost;
                var advance = tracker.confirm(seq, pos(seq + 1), lost);
                reported += advance.passedLoss() + advance.heldLoss();
            }
            reported += tracker.seal();

            assertEquals(expected, reported, "round " + round + ", order " + order + ", seal at " + sealAt);
        }
    }
}
