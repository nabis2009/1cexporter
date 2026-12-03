package com.onec.log.exporter.spill;

import java.nio.file.Path;

/**
 * Notified by {@link DiskSpillWriter} around the moment a spill file becomes visible to the replay
 * service, so the watermark coordinator can claim the path before anyone else can act on it.
 *
 * <p>Exists because the two facts needed to hold the cursor are known in different places: the file
 * path is born inside {@code DiskSpillWriter.writeAtomically}, while the batch's {@code dispatchSeq}
 * lives in {@code EventLogExporter.WriterTask} and only reaches the coordinator after the spill has
 * unwound back through the decorator. Between those two points the file is already on disk and the
 * replay thread can consume it. This listener closes that gap without teaching either side about the
 * other: the writer reports a path, the exporter reports a sequence.
 *
 * <p>Deliberately <em>not</em> called {@code reserve}: {@link DiskSpillWriter} already has a private
 * {@code reserve(int)} that reserves <em>bytes</em> under the write lock, and two unrelated
 * reservations under one name in one class is a trap.
 */
interface SpillCommitListener {

    /**
     * The file is about to become visible to {@code listSpillFiles()}.
     *
     * <p>Called <strong>before</strong> the writer takes its write lock, which is what makes the
     * notification safely ordered: the replay thread can only learn about the file through
     * {@code listSpillFiles()}, and that takes the matching read lock.
     *
     * @param spillFile the path the batch is being committed to
     */
    void onSpillCommitting(Path spillFile);

    /**
     * The commit did not happen — the file will never appear in the directory.
     *
     * @param spillFile the path passed to {@link #onSpillCommitting}
     */
    void onSpillAborted(Path spillFile);

    /** Does nothing; used when no coordinator is attached. */
    SpillCommitListener NOOP = new SpillCommitListener() {
        @Override
        public void onSpillCommitting(Path spillFile) {
            // no-op
        }

        @Override
        public void onSpillAborted(Path spillFile) {
            // no-op
        }
    };
}
