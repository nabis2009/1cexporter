package com.onec.log.core;

/**
 * Read-only view over the set of event positions the orchestrator has classified as
 * "poison" — events whose reference resolution repeatedly timed out.
 *
 * <p>The converter consults this before resolving references: a poison event is skipped
 * (reported as an empty conversion) instead of being retried forever, which would otherwise
 * livelock the exporter session on a deterministically unresolvable reference. Positions are
 * identified by the pair {@code (fileName, endPosition)}.
 *
 * <p>Implementations must be safe to call concurrently. The default {@link #NONE} treats no
 * position as poison and is the value used everywhere except a live exporter session
 * (CLI, tests, standalone conversion).
 */
@FunctionalInterface
public interface PoisonPositions {

    /** Never treats any position as poison. */
    PoisonPositions NONE = (fileName, endPosition) -> false;

    /**
     * @param fileName the .lgp file the event was read from
     * @param endPosition the event's end position within that file
     * @return {@code true} if this position is a known poison record and must be skipped
     */
    boolean contains(String fileName, long endPosition);
}
