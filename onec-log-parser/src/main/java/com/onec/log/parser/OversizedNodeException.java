package com.onec.log.parser;

import java.io.IOException;

/**
 * A single node exceeded the pending-data limit and its buffer was discarded.
 *
 * <p>Raised instead of reporting "no more nodes". The guard itself is an OOM protection and stays,
 * but the way it used to surface was the problem: the buffer was dropped, the reader returned
 * {@code null}, and {@code null} is how {@code LgpReader} signals end of file. The caller therefore
 * treated a discarded chunk of the log as a clean end of stream, and the real error only appeared on
 * the <em>next</em> call. That indistinguishability is what {@code LgpReader} itself calls silent data
 * loss in the comment guarding its skip loop.
 *
 * <p>Carries the number of discarded characters so the caller can record how much was lost rather
 * than merely that something was.
 */
public class OversizedNodeException extends IOException {

    private final long droppedChars;

    public OversizedNodeException(String message, long droppedChars) {
        super(message);
        this.droppedChars = droppedChars;
    }

    /** Number of characters discarded from the pending buffer. */
    public long getDroppedChars() {
        return droppedChars;
    }
}
