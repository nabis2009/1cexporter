package com.onec.log.exporter.spill;

import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class SpillWatermarkCoordinatorTest {

    private final List<long[]> advanced = new CopyOnWriteArrayList<>();
    private final AtomicInteger lostTotal = new AtomicInteger();

    private SpillWatermarkCoordinator newCoordinator() {
        return new SpillWatermarkCoordinator(
                (seq, pos) -> advanced.add(new long[]{seq, pos.getEndPosition()}),
                lostTotal::addAndGet);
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
    void reconcileEvicted_advancesAndRecordsLoss_forVanishedRegisteredFile() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path evicted = Path.of("/spill/spill-1-2.jsonl");
        c.register(evicted, 7L, pos(200), 42);

        // The evicted file is no longer present on disk.
        c.reconcileEvicted(Set.of());

        assertThat(lostTotal.get()).isEqualTo(42);
        assertThat(advanced).hasSize(1);
        assertThat(advanced.get(0)).containsExactly(7L, 200L);
        assertThat(c.pendingCount()).isZero();
    }

    @Test
    void reconcileEvicted_keepsStillPresentFile() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path alive = Path.of("/spill/spill-1-3.jsonl");
        c.register(alive, 9L, pos(300), 3);

        c.reconcileEvicted(Set.of(alive));

        assertThat(lostTotal.get()).isZero();
        assertThat(advanced).isEmpty();
        assertThat(c.pendingCount()).isEqualTo(1);
    }

    @Test
    void replayedFile_isNotDoubleCountedByLaterReconcile() {
        SpillWatermarkCoordinator c = newCoordinator();
        Path file = Path.of("/spill/spill-1-4.jsonl");
        c.register(file, 11L, pos(400), 5);

        c.onReplayed(file);
        // A later reconcile cycle no longer sees this file on disk, but it was already replayed.
        c.reconcileEvicted(Set.of());

        assertThat(lostTotal.get()).isZero();
        assertThat(advanced).hasSize(1);
        assertThat(advanced.get(0)).containsExactly(11L, 400L);
    }

    @Test
    void register_nullFile_isIgnored() {
        SpillWatermarkCoordinator c = newCoordinator();
        c.register(null, 1L, pos(1), 1);
        assertThat(c.pendingCount()).isZero();
    }
}
