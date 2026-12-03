package com.onec.log.exporter.spill;

import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;

/**
 * Signals that event log items were successfully spilled to the disk buffer
 * instead of being written to the primary storage.
 *
 * <p>Thrown by {@link FallbackEventLogWriter} when the primary writer fails
 * and items are redirected to {@link DiskSpillWriter}. This exception propagates
 * up to {@link com.onec.log.exporter.EventLogExporter} which logs the spill
 * at DEBUG level without counting items as lost.
 *
 * <p>Carries the {@link #getSpillFile() spill file path} so the exporter can
 * associate the batch's dispatch sequence with the on-disk file. The cursor
 * watermark is then held back until {@link SpillReplayService} replays that file
 * and confirms the sequence (see {@code docs/design/spill-rpo.md}).
 *
 * <p>Treated as non-retryable by
 * {@link com.onec.log.exporter.retry.ExponentialBackoffRetry} to avoid
 * redundant retry attempts for already-spilled data.
 *
 * @see FallbackEventLogWriter
 * @see DiskSpillWriter
 * @see SpillReplayService
 */
public final class SpilledToBufferException extends RuntimeException {

    private final transient @Nullable Path spillFile;

    /**
     * Creates the exception.
     *
     * <p>There is deliberately no two-argument overload defaulting the file to {@code null}. A spilled
     * batch whose file is unknown cannot be registered with the watermark coordinator, so replay can
     * never resolve its dispatch sequence and the exporter has to account it as loss. Making the
     * argument mandatory turns that invariant into a compile error instead of a convention; callers
     * that genuinely have no file must pass {@code null} explicitly and thereby state so.
     *
     * @param spilledCount number of items written to the spill buffer
     * @param cause        the primary-write failure that triggered the spill
     * @param spillFile    the file the batch landed in; {@code null} only when it is truly unknown
     */
    public SpilledToBufferException(int spilledCount, Throwable cause, @Nullable Path spillFile) {
        super("Spilled %d items to disk buffer".formatted(spilledCount), cause);
        this.spillFile = spillFile;
    }

    /**
     * Returns the spill file the batch was written to, or {@code null} when the writer could not
     * determine it. Used by the exporter to map the batch's dispatch sequence to the file so the
     * watermark advances only after the file is successfully replayed.
     *
     * @return the spill file path, or {@code null}
     */
    public @Nullable Path getSpillFile() {
        return spillFile;
    }
}
