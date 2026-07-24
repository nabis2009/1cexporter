package com.onec.log.core.exception;

/**
 * Thrown when resolving an event's .lgf references exceeds the configured timeout.
 *
 * <p>Unlike a malformed event (which the converter reports as an empty result and the
 * reader silently skips), a resolution timeout is a transient/infrastructure condition:
 * the event itself is valid and must not be dropped. This exception therefore propagates
 * out of the converter and reader so the exporter session restarts and re-reads the event
 * from the persisted cursor (at-least-once).
 *
 * <p>It carries the event's {@code fileName} and {@code endPosition} so the orchestrator
 * ({@code ExportersManager}) can count consecutive failures at the same position and, after
 * a bounded number of restarts, treat the event as a poison record (skip it with a loud
 * error and a metric) to avoid an infinite restart loop on a deterministically unresolvable
 * reference.
 */
public class ReferenceResolutionTimeoutException extends OnecLogException {

    private final String fileName;
    private final long endPosition;

    public ReferenceResolutionTimeoutException(String fileName, long endPosition, Throwable cause) {
        super("Reference resolution timed out for event in file '" + fileName
                + "' at position " + endPosition, cause);
        this.fileName = fileName;
        this.endPosition = endPosition;
    }

    public String getFileName() {
        return fileName;
    }

    public long getEndPosition() {
        return endPosition;
    }
}
