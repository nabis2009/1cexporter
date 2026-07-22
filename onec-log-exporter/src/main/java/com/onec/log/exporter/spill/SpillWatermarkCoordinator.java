package com.onec.log.exporter.spill;

import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;

/**
 * Bridges spilled batches to the exporter's gap-free cursor watermark so the durable cursor never
 * advances past data that is only on the local (unreplicated) spill disk.
 *
 * <p>See {@code docs/design/spill-rpo.md}. Lifecycle, per export session:
 * <ol>
 *   <li>On spill, the exporter calls {@link #register} with the batch's dispatch sequence, end
 *       position and item count. The sequence is intentionally <em>not</em> confirmed to the
 *       watermark tracker, so the gap-free prefix (and thus the durable cursor) stalls on it.</li>
 *   <li>When {@link SpillReplayService} successfully replays the file, it calls {@link #onReplayed};
 *       the sequence is confirmed and the watermark advances.</li>
 *   <li>If a registered file disappears without being replayed (TTL/size eviction — the data is lost),
 *       {@link #reconcileEvicted} accounts the loss and advances the watermark past it, so a single
 *       evicted batch cannot freeze the cursor forever.</li>
 * </ol>
 *
 * <p>Thread-safe: {@link #register} runs on exporter writer threads, {@link #onReplayed}/
 * {@link #reconcileEvicted} on the replay thread; state is a {@link ConcurrentHashMap} and the
 * supplied callbacks ({@code advanceWatermark} → tracker/persister, {@code recordLoss} → metrics)
 * are themselves thread-safe.
 */
public final class SpillWatermarkCoordinator {

    /**
     * Confirms a dispatch {@code seq} + end position to the watermark. Primitive-specialized (unlike
     * {@code BiConsumer<Long, EventLogPosition>}) to avoid boxing the sequence per replayed batch and
     * the nullable-unboxing it would imply on the {@code Long} parameter.
     */
    @FunctionalInterface
    public interface WatermarkConfirmer {
        void confirm(long seq, EventLogPosition position);
    }

    private record Pending(long seq, EventLogPosition position, int itemCount) {}

    private final Map<Path, Pending> pending = new ConcurrentHashMap<>();
    private final WatermarkConfirmer advanceWatermark;
    private final IntConsumer recordLoss;

    /**
     * @param advanceWatermark confirms a dispatch sequence + position to the watermark (tracker/persister)
     * @param recordLoss       records lost item count for evicted-without-replay batches
     */
    public SpillWatermarkCoordinator(WatermarkConfirmer advanceWatermark,
                                     IntConsumer recordLoss) {
        this.advanceWatermark = Objects.requireNonNull(advanceWatermark, "advanceWatermark must not be null");
        this.recordLoss = Objects.requireNonNull(recordLoss, "recordLoss must not be null");
    }

    /** Records that the batch with dispatch {@code seq} was spilled to {@code spillFile} (held back). */
    public void register(@Nullable Path spillFile, long seq, EventLogPosition position, int itemCount) {
        if (spillFile == null) {
            return;
        }
        pending.put(spillFile, new Pending(seq, position, itemCount));
    }

    /**
     * Confirms the sequence of a successfully replayed file to the watermark. A no-op for files not
     * registered in this session (e.g. left over from a previous process) — the cursor was never
     * advanced past them, so there is nothing to confirm.
     */
    public void onReplayed(@Nullable Path spillFile) {
        if (spillFile == null) {
            return;
        }
        Pending p = pending.remove(spillFile);
        if (p != null) {
            advanceWatermark.confirm(p.seq(), p.position());
        }
    }

    /**
     * Reconciles against the set of files still present on disk. Any registered (never-replayed) file
     * that is gone was evicted (TTL/size) — its data is lost; account it and advance the watermark past
     * it so the cursor does not freeze permanently.
     *
     * @param aliveFiles spill files currently on disk
     */
    public void reconcileEvicted(Set<Path> aliveFiles) {
        for (Path path : Set.copyOf(pending.keySet())) {
            if (!aliveFiles.contains(path)) {
                Pending p = pending.remove(path);
                if (p != null) {
                    recordLoss.accept(p.itemCount());
                    advanceWatermark.confirm(p.seq(), p.position());
                }
            }
        }
    }

    /** Number of spilled-but-not-yet-resolved batches (for diagnostics / stall detection). */
    public int pendingCount() {
        return pending.size();
    }
}
