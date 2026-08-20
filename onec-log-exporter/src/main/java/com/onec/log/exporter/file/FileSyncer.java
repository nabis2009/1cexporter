package com.onec.log.exporter.file;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Forces written data out of the page cache and onto the physical device.
 *
 * <p>Exists as a seam rather than a direct {@code channel.force(true)} call for two reasons. First,
 * the durability of a write is not observable from Java — no API reports whether bytes reached the
 * device — so the only way to test the ordering guarantee ("data is durable before the cursor
 * advances") is to record the calls. Second, {@code onec.log.file.fsync=false} is implemented by
 * substituting {@link #NOOP} instead of threading a boolean through {@link FileStorage#writeSync},
 * which keeps the write path free of durability branching.
 *
 * @see FileStorage
 */
@FunctionalInterface
interface FileSyncer {

    /** Forces file contents and metadata to the device. */
    void force(FileChannel channel) throws IOException;

    /**
     * Forces the directory entry of a newly created file.
     *
     * <p>Fsyncing a file guarantees its <em>contents</em> survive a power loss, not that the name
     * under which they are reachable does: on POSIX the directory entry lives in the parent
     * directory and needs its own fsync. Called only when a file is actually created (first write
     * and each rotation), never per batch.
     *
     * <p>Default implementation, shared by every syncer that does real I/O: opening a directory as
     * a channel is not portable, and on Windows it throws. That is not an error to report — NTFS
     * journals directory entries anyway — so the failure is swallowed by {@link FileStorage} rather
     * than here, where the reason could not be explained.
     */
    default void forceDirectory(Path directory) throws IOException {
        try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) {
            dir.force(true);
        }
    }

    /** Real durability: contents plus metadata. */
    FileSyncer DEFAULT = channel -> channel.force(true);

    /** {@code onec.log.file.fsync=false}: writes stay in the page cache, RPO is not guaranteed. */
    FileSyncer NOOP = new FileSyncer() {
        @Override
        public void force(FileChannel channel) {
            // Intentionally empty: durability explicitly disabled by configuration.
        }

        @Override
        public void forceDirectory(Path directory) {
            // Intentionally empty: see force(FileChannel).
        }
    };
}
