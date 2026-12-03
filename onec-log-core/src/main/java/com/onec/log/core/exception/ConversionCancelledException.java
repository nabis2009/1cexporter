package com.onec.log.core.exception;

/**
 * Signals that the caller cancelled the conversion of an event while its references were being resolved.
 *
 * <p>The resolution tasks see the caller's cancellation and may finish without having read what they were
 * asked for: {@code LgfReader} leaves its read early and answers with an empty value. An event built from
 * such answers would go to storage with an empty user, computer or metadata, and the cursor would move
 * past it, so the converter throws this instead of building the event (#148).
 *
 * <p>Not a malformed event and not a failure: nothing is counted or logged above DEBUG. The reader returns
 * no event, the session that cancelled ends, and the next one reads the event again from the persisted
 * cursor. Cancellation wins over a failure or a timeout of the resolution, but not over an {@link Error}.
 */
public class ConversionCancelledException extends OnecLogException {

    public ConversionCancelledException(String message) {
        super(message);
    }

    /**
     * @param cause the failure or timeout of the resolution the cancellation took the place of, if any
     */
    public ConversionCancelledException(String message, Throwable cause) {
        super(message, cause);
    }
}
