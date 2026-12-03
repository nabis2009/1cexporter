package com.onec.log.core.exception;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Thrown when a required log file (LGF/LGP) or list file (LST) is not found or inaccessible.
 *
 * <p>The thrower may name the missing file ({@link #getMissingFile()}): a reader factory throws this for
 * the {@code .lgp} of the cursor and for the {@code .lgf} alike, and only the first is a rotation by 1C
 * that the exporter answers by reading the log from its start (#153). Thrown without a file — the
 * constructors that take none, a third-party reader factory — it is taken for the cursor's {@code .lgp},
 * as before.
 */
public class LogFileNotFoundException extends OnecLogException {

    /** The missing file as a string — {@link Path} is not serializable; {@code null} if not named. */
    private final String missingFile;

    public LogFileNotFoundException(String message) {
        super(message);
        this.missingFile = null;
    }

    public LogFileNotFoundException(String message, Throwable cause) {
        super(message, cause);
        this.missingFile = null;
    }

    /**
     * @param missingFile the file that is missing
     */
    public LogFileNotFoundException(String message, Path missingFile) {
        super(message);
        this.missingFile = Objects.requireNonNull(missingFile, "missingFile cannot be null").toString();
    }

    /**
     * @return the missing file, or {@code null} if the thrower did not name it
     */
    public Path getMissingFile() {
        return missingFile != null ? Path.of(missingFile) : null;
    }
}
