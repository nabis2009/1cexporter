package com.onec.log.exporter.spill;

import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class SpillWatermarkCoordinatorTest {

    private final List<long[]> advanced = new CopyOnWriteArrayList<>();
    /** Losses that ride a confirmation to the watermark — they count once the cursor moves past them. */
    private final AtomicInteger lostTotal = new AtomicInteger();
    /** Losses charged beside the watermark: only files whose cursor was already released (ADR-0008). */
    private final AtomicInteger chargedTotal = new AtomicInteger();

    private void confirm(long seq, EventLogPosition pos, int lostEvents) {
        advanced.add(new long[]{seq, pos.getEndPosition()});
        lostTotal.addAndGet(lostEvents);
    }

    private SpillWatermarkCoordinator newCoordinator() {
        return new SpillWatermarkCoordinator(this::confirm, chargedTotal::addAndGet);
    }

    private final AtomicLong clock = new AtomicLong();

    /** Coordinator whose TTL purge is driven by {@link #clock} instead of the wall clock. */
    private SpillWatermarkCoordinator newCoordinatorWithFakeClock() {
        return new SpillWatermarkCoordinator(this::confirm, chargedTotal::addAndGet, clock::get);
    }

    private static EventLogPosition pos(long endPosition) {
        return new EventLogPosition("20250101000000.lgp", endPosition, 0L, endPosition);
    }

    @Test
    void onReplayed_confirmsRegisteredSeq_andDoesNotRecordLoss() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-1-1.jsonl");
        c.register(file, 5L, pos(100), 10);

        c.onReplayed(file);

        assertThat(advanced).hasSize(1);
        assertThat(advanced.get(0)).containsExactly(5L, 100L);
        assertThat(lostTotal.get()).isZero();
        assertThat(c.pendingCount()).isZero();
    }

    @Test
    void onReplayed_unknownFile_isNoOp() {
        SpillWatermarkCoordinator c = newCoordinator();

        c.onReplayed(Path.of("/spill/never-registered.jsonl"));

        assertThat(advanced).isEmpty();
        assertThat(lostTotal.get()).isZero();
    }

    @Test
    void reconcileEvicted_advancesAndRecordsLoss_forVanishedRegisteredFile() throws java.io.IOException {
        SpillWatermarkCoordinator c = newCoordinator();
        Path evicted = Path.of("/spill/spill-1-2.jsonl");
        c.register(evicted, 7L, pos(200), 42);

        // The evicted file is no longer present on disk.
        c.reconcileEvicted(() -> Set.of());

        assertThat(lostTotal.get())
                .as("the loss rides the confirmation: it counts once the cursor moves past the batch")
                .isEqualTo(42);
        assertThat(chargedTotal.get())
                .as("not charged beside the watermark — the cursor may never get past it (ADR-0012)")
                .isZero();
        assertThat(advanced).hasSize(1);
        assertThat(advanced.get(0)).containsExactly(7L, 200L);
        assertThat(c.pendingCount()).isZero();
    }

    @Test
    void reconcileEvicted_keepsStillPresentFile() throws java.io.IOException {
        SpillWatermarkCoordinator c = newCoordinator();
        Path alive = Path.of("/spill/spill-1-3.jsonl");
        c.register(alive, 9L, pos(300), 3);

        c.reconcileEvicted(() -> Set.of(alive));

        assertThat(lostTotal.get()).isZero();
        assertThat(advanced).isEmpty();
        assertThat(c.pendingCount()).isEqualTo(1);
    }

    @Test
    void replayedFile_isNotDoubleCountedByLaterReconcile() throws java.io.IOException {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-1-4.jsonl");
        c.register(file, 11L, pos(400), 5);

        c.onReplayed(file);
        // A later reconcile cycle no longer sees this file on disk, but it was already replayed.
        c.reconcileEvicted(() -> Set.of());

        assertThat(lostTotal.get()).isZero();
        assertThat(advanced).hasSize(1);
        assertThat(advanced.get(0)).containsExactly(11L, 400L);
    }

    /**
     * Red without the two-phase protocol: {@code onReplayed} on an unbound file was a silent no-op,
     * the late {@code register} stored a stale entry, and the next reconcile — seeing the file gone —
     * charged the batch as a loss although replay had delivered it. That is issue #24, W-3a.
     */
    @Test
    void replayBeforeRegister_confirmsWithoutLoss() throws java.io.IOException {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-2-1.jsonl");
        c.commitListener().onSpillCommitting(file);

        c.onReplayed(file);
        c.register(file, 5L, pos(100), 10);
        c.reconcileEvicted(() -> Set.of());

        assertThat(advanced).hasSize(1);
        assertThat(advanced.get(0)).containsExactly(5L, 100L);
        assertThat(lostTotal.get()).isZero();
        assertThat(c.isEmpty()).isTrue();
    }

    /**
     * Red if {@code reconcileEvicted} touched unbound entries: the reconcile snapshot is taken from a
     * directory listing, and it can be taken after the commit notification but before the file is
     * moved into place — the writer is still waiting on its write lock. Charging that as an eviction
     * would re-create the very false loss this protocol removes.
     */
    @Test
    void reconcileDuringCommit_doesNotChargeLoss() throws java.io.IOException {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-2-2.jsonl");
        c.commitListener().onSpillCommitting(file);

        // Listing ran while the file was still the temp file: it is simply not there yet.
        c.reconcileEvicted(() -> Set.of());
        // Pin the rule itself, not only its consequence: the claim must survive the reconcile.
        // Without this the test also passes when reconcile silently drops unbound entries.
        assertThat(c.unboundCount()).isEqualTo(1);

        c.register(file, 6L, pos(120), 8);

        assertThat(lostTotal.get()).isZero();
        assertThat(advanced).isEmpty();
        assertThat(c.pendingCount()).isEqualTo(1);
    }

    /**
     * Red while the entry's state was inspected after the listing instead of before it. The listing is
     * the moment the decision has to be anchored to: a file missing from it was legitimately invisible
     * then (the writer had announced the commit but not yet moved it into place), so an entry that
     * binds afterwards is bound now but was not bound when the absence was observed. Charging it as an
     * eviction records a loss and confirms the cursor for a batch whose file is alive on disk — the
     * same false {@code events.lost} the protocol was written to remove, only with a narrower window.
     *
     * <p>The supplier is the interleaving point, which makes the race deterministic here: the bind runs
     * exactly while the directory is being read, no latches and no threads.
     */
    @Test
    void bindDuringTheListing_isNotChargedAsAnEviction() throws java.io.IOException {
        SpillWatermarkCoordinator c = newCoordinator();
        // An unrelated bound file, so the reconcile actually reaches the listing: with nothing bound
        // it returns before reading the directory at all, and the interleaving below cannot occur.
        Path other = Path.of("/spill/spill-2-8.jsonl");
        c.register(other, 8L, pos(280), 3);

        Path file = Path.of("/spill/spill-2-9.jsonl");
        c.commitListener().onSpillCommitting(file);

        c.reconcileEvicted(() -> {
            c.register(file, 9L, pos(300), 5);
            return Set.of(other);
        });

        assertThat(lostTotal.get())
                .as("файл жив на диске, потери быть не может")
                .isZero();
        assertThat(advanced)
                .as("курсор не должен подтверждаться раньше доставки")
                .isEmpty();
        assertThat(c.pendingCount())
                .as("привязка обязана уцелеть и продолжать держать курсор")
                .isEqualTo(2);
    }

    @Test
    void evictionBeforeRegister_confirmsWithLossOnNextCycle() throws java.io.IOException {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-2-3.jsonl");
        c.commitListener().onSpillCommitting(file);

        c.reconcileEvicted(() -> Set.of());          // unbound — untouched
        c.register(file, 7L, pos(200), 42);    // binds the sequence
        c.reconcileEvicted(() -> Set.of());          // now bound and gone → a real loss

        assertThat(lostTotal.get()).isEqualTo(42);
        assertThat(advanced).hasSize(1);
        assertThat(advanced.get(0)).containsExactly(7L, 200L);
    }

    @Test
    void abortedCommit_leavesNoTrace() throws java.io.IOException {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-2-4.jsonl");

        c.commitListener().onSpillCommitting(file);
        c.commitListener().onSpillAborted(file);
        c.onReplayed(file);
        c.reconcileEvicted(() -> Set.of());

        assertThat(advanced).isEmpty();
        assertThat(lostTotal.get()).isZero();
        assertThat(c.isEmpty()).isTrue();
    }

    @Test
    void abortAfterBind_keepsTheBoundEntry() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-2-5.jsonl");
        c.commitListener().onSpillCommitting(file);
        c.register(file, 8L, pos(220), 4);

        c.commitListener().onSpillAborted(file);

        assertThat(c.pendingCount()).isEqualTo(1);
    }

    @Test
    void registerWithoutCommitNotify_behavesAsBefore() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-2-6.jsonl");

        c.register(file, 9L, pos(240), 2);
        c.onReplayed(file);

        assertThat(advanced).hasSize(1);
        assertThat(lostTotal.get()).isZero();
    }

    @Test
    void unboundEntriesArePurgedAfterTtl_withoutLossOrConfirm() {
        SpillWatermarkCoordinator c = newCoordinatorWithFakeClock();
        Path committing = Path.of("/spill/spill-2-7.jsonl");
        Path resolved = Path.of("/spill/spill-2-8.jsonl");
        c.commitListener().onSpillCommitting(committing);
        c.commitListener().onSpillCommitting(resolved);
        c.onReplayed(resolved);
        assertThat(c.unboundCount()).isEqualTo(2);

        clock.addAndGet(SpillWatermarkCoordinator.UNBOUND_TTL_NANOS + 1);
        c.purgeExpired();

        assertThat(c.unboundCount()).isZero();
        assertThat(advanced).isEmpty();
        assertThat(lostTotal.get()).isZero();
    }

    @Test
    void boundEntryIsNeverPurgedByTtl() {
        SpillWatermarkCoordinator c = newCoordinatorWithFakeClock();
        Path file = Path.of("/spill/spill-2-9.jsonl");
        c.commitListener().onSpillCommitting(file);
        c.register(file, 10L, pos(260), 1);

        clock.addAndGet(SpillWatermarkCoordinator.UNBOUND_TTL_NANOS * 10);
        c.purgeExpired();

        assertThat(c.pendingCount()).isEqualTo(1);
        assertThat(advanced).isEmpty();
        assertThat(lostTotal.get()).isZero();
    }

    @Test
    void register_nullFile_isIgnored() {
        SpillWatermarkCoordinator c = newCoordinator();
        c.register(null, 1L, pos(1), 1);
        assertThat(c.pendingCount()).isZero();
    }

    @Test
    void onQuarantined_heldFile_confirmsAndReturnsBoundCount() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-1-1.jsonl");
        c.register(file, 5L, pos(100), 10);

        int events = c.onQuarantined(file, 999);

        assertThat(events).as("the bound count wins over the caller's").isEqualTo(10);
        assertThat(advanced).hasSize(1);
        assertThat(advanced.get(0)).containsExactly(5L, 100L);
        assertThat(lostTotal.get()).isZero();
    }

    /**
     * A quarantine between commit and bind: the bind that follows must confirm, exactly as after a
     * replay, or the sequence would stay unconfirmed and hold the cursor forever.
     */
    @Test
    void onQuarantined_committingFile_bindConfirms() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-1-1.jsonl");
        c.commitListener().onSpillCommitting(file);

        int events = c.onQuarantined(file, 10);
        assertThat(advanced).isEmpty();
        c.register(file, 5L, pos(100), 10);

        assertThat(events).isEqualTo(10);
        assertThat(advanced).hasSize(1);
        assertThat(c.pendingCount()).isZero();
    }

    /** No precondition on the caller: a file this session does not hold released nothing to count. */
    @Test
    void onQuarantined_fileNotHeld_countsNothing() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path replayed = Path.of("/spill/spill-1-3.jsonl");
        c.commitListener().onSpillCommitting(replayed);
        c.onReplayed(replayed);

        assertThat(c.onQuarantined(Path.of("/spill/foreign.jsonl"), 10)).isZero();
        assertThat(c.onQuarantined(replayed, 10)).as("resolved: delivered, nothing to release").isZero();
        assertThat(advanced).isEmpty();
    }

    /** Decides the released mark on the quarantined name: only files this session committed. */
    @Test
    void holds_onlyFilesThisSessionCommittedAndHasNotResolved() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path held = Path.of("/spill/spill-1-1.jsonl");
        Path committing = Path.of("/spill/spill-1-2.jsonl");
        Path replayed = Path.of("/spill/spill-1-3.jsonl");
        c.register(held, 5L, pos(100), 10);
        c.commitListener().onSpillCommitting(committing);
        c.commitListener().onSpillCommitting(replayed);
        c.onReplayed(replayed);

        assertThat(c.holds(held)).isTrue();
        assertThat(c.holds(committing)).isTrue();
        assertThat(c.holds(replayed)).as("resolved: delivered, nothing to release").isFalse();
        assertThat(c.holds(Path.of("/spill/foreign.jsonl"))).isFalse();
        assertThat(c.holds(null)).isFalse();
    }

    @Test
    void chargeLoss_recordsBesideTheWatermark() {
        SpillWatermarkCoordinator c = newCoordinator();

        c.chargeLoss(17);
        c.chargeLoss(0);

        assertThat(chargedTotal.get())
                .as("a released file's cursor is already past it, so its deletion is a loss at once")
                .isEqualTo(17);
        assertThat(advanced).isEmpty();
        assertThat(lostTotal.get()).isZero();
    }
}
