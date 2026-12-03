package com.onec.log.core.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * Installs a JVM-wide {@link Thread.UncaughtExceptionHandler} that routes uncaught exceptions from
 * directly spawned threads ({@link Thread}, {@code Thread.ofVirtual().start(...)}) to SLF4J/Logback
 * at {@code ERROR} level with stack traces instead of writing only to {@code System.err} (#142).
 */
public final class UncaughtExceptionLogging {

    private static final Thread.UncaughtExceptionHandler DEFAULT_HANDLER =
            (thread, throwable) -> handleUncaught(
                    LoggerFactory.getLogger(UncaughtExceptionLogging.class), thread, throwable);

    private UncaughtExceptionLogging() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Installs the default uncaught exception handler for the JVM.
     * Should be called early by application entry points before background threads are started.
     */
    public static void installDefaultHandler() {
        Thread.setDefaultUncaughtExceptionHandler(DEFAULT_HANDLER);
    }

    /**
     * Returns an uncaught exception handler that logs failures to the supplied logger.
     */
    public static Thread.UncaughtExceptionHandler loggingHandler(Logger logger) {
        Objects.requireNonNull(logger, "logger must not be null");
        return (thread, throwable) -> handleUncaught(logger, thread, throwable);
    }

    static void handleUncaught(Logger logger, Thread thread, Throwable throwable) {
        String threadName = thread != null ? thread.getName() : "unknown";
        try {
            logger.error("Uncaught exception in thread '{}'", threadName, throwable);
        } catch (Throwable loggingFailure) { // NOSONAR java:S1181 - last-resort fallback if logging itself fails
            System.err.println( // NOSONAR java:S106 - last-resort fallback when SLF4J/Logback fails
                    "Failed to log uncaught exception in thread '" + threadName + "': " + loggingFailure);
            if (throwable != null) {
                throwable.printStackTrace(System.err);
            }
        }
    }
}
