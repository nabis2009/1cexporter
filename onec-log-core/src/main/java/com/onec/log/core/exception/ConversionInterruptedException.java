package com.onec.log.core.exception;

/**
 * Signals that event conversion was interrupted rather than failing on the event's content.
 *
 * <p>Exists to keep an interrupt from being mistaken for a malformed event. Reference resolution runs
 * on virtual threads, and an {@code InterruptedException} there used to be wrapped in a
 * {@link LogParseException}: the converter's catch turned that into an empty result, the reader
 * counted a skipped event and moved on, and the event was lost for good — the cursor had already
 * advanced past it.
 *
 * <p>Like {@link ReferenceResolutionTimeoutException}, this is an infrastructure condition, not bad
 * data, so it propagates out of the converter and reader. In practice an interrupt arrives during
 * shutdown, where propagating simply ends the session; if it arrives while running, the session
 * restarts and re-reads the event from the persisted cursor (at-least-once).
 *
 * <p>The interrupt status is restored at the throw site, so callers that block again observe it.
 */
public class ConversionInterruptedException extends OnecLogException {

    public ConversionInterruptedException(String message, Throwable cause) {
        super(message, cause);
    }
}
