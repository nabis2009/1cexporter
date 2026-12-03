package com.onec.log.core.exception;

import java.util.Objects;

/**
 * Thrown when resolving an event's references failed, rather than timed out, was interrupted or cancelled:
 * the {@code .lgf} could not be read or is missing, its reader is disposed, or a reference provider threw.
 * The cause is the failure itself.
 *
 * <p>Not a malformed event: the record is fine, its references broke — the {@code .lgf}, the environment or
 * the provider. An empty result would drop the event with the cursor already past it, so the converter throws
 * this instead, the session fails, and the next one reads the event again from the persisted cursor
 * (ADR-0017). No poison record either: skipping the event would not cure the cause, and the next event with
 * an uncached reference would break the same way. Unlike {@link ReferenceResolutionTimeoutException}, it does
 * not count towards one.
 *
 * <p>A reference that is simply not in the {@code .lgf} is not a failure: the provider answers it with an
 * empty value.
 */
public class ReferenceResolutionException extends OnecLogException {

    private final String fileName;
    private final long endPosition;

    public ReferenceResolutionException(String fileName, long endPosition, Throwable cause) {
        super("Resolving the references of the event at position " + endPosition + " of file '" + fileName
                + "' failed", Objects.requireNonNull(cause, "cause cannot be null"));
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
