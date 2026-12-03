package com.onec.log.cli.commands;

import com.onec.log.core.CancellationToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Coordinates JVM shutdown signals (SIGINT / Ctrl+C, SIGTERM) with the active {@link ExportCommand}
 * execution (GitLab #67).
 *
 * <p>On SIGINT/SIGTERM the JVM runs registered shutdown hooks and halts as soon as all hooks return,
 * without waiting for non-daemon threads or running {@code finally} blocks still on their stacks.
 * This coordinator mirrors {@code ShutdownCoordinator} in {@code onec-log-manager}:
 * <ol>
 *   <li>{@link #onShutdownSignal()} raises the cooperative {@link CancellationToken}, records a hard
 *       deadline ({@code shutdownTimeout}), notifies the waiting write path, and blocks on
 *       {@code completed} for at most {@code shutdownTimeout + hookMargin}.</li>
 *   <li>The main export thread stops reading, flushes any buffered batch / stdout within the remaining
 *       budget, closes the storage writer and log readers, and calls {@link #markCompleted()}.</li>
 *   <li>If cleanup exceeds the budget, the hook prints an explicit warning to stderr and returns so
 *       the JVM exits instead of hanging until SIGKILL.</li>
 * </ol>
 */
final class CliShutdownCoordinator {

    private static final Logger logger = LoggerFactory.getLogger(CliShutdownCoordinator.class);

    static final Duration DEFAULT_HOOK_MARGIN = Duration.ofSeconds(2);
    private static final String HOOK_THREAD_NAME = "onec-log-cli-shutdown";

    private final Duration shutdownTimeout;
    private final Duration hookMargin;
    private final Consumer<String> stderrReporter;

    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private final AtomicLong deadlineNanos = new AtomicLong(0L);
    private final CountDownLatch completed = new CountDownLatch(1);
    private final AtomicReference<Runnable> onStopListener = new AtomicReference<>();

    CliShutdownCoordinator(Duration shutdownTimeout, Consumer<String> stderrReporter) {
        this(shutdownTimeout, DEFAULT_HOOK_MARGIN, stderrReporter);
    }

    CliShutdownCoordinator(Duration shutdownTimeout, Duration hookMargin, Consumer<String> stderrReporter) {
        Objects.requireNonNull(shutdownTimeout, "shutdownTimeout must not be null");
        Objects.requireNonNull(hookMargin, "hookMargin must not be null");
        if (shutdownTimeout.isNegative() || shutdownTimeout.isZero()) {
            throw new IllegalArgumentException("shutdownTimeout must be positive");
        }
        if (hookMargin.isNegative()) {
            throw new IllegalArgumentException("hookMargin must not be negative");
        }
        this.shutdownTimeout = shutdownTimeout;
        this.hookMargin = hookMargin;
        this.stderrReporter = stderrReporter;
    }

    CancellationToken cancellationToken() {
        return stopRequested::get;
    }

    boolean isStopRequested() {
        return stopRequested.get();
    }

    Duration shutdownTimeout() {
        return shutdownTimeout;
    }

    /**
     * Registers a one-shot callback invoked when a shutdown signal arrives. If shutdown was already
     * requested before registration, the callback runs immediately so no signal can be missed.
     */
    void setOnStopListener(Runnable listener) {
        onStopListener.set(listener);
        if (stopRequested.get()) {
            Runnable pending = onStopListener.getAndSet(null);
            if (pending != null) {
                pending.run();
            }
        }
    }

    void clearOnStopListener() {
        onStopListener.set(null);
    }

    /**
     * Returns the time left inside {@code shutdownTimeout} after the signal arrived, or the full
     * {@code shutdownTimeout} if no signal has been received yet.
     */
    Duration remainingBudget() {
        if (!stopRequested.get()) {
            return shutdownTimeout;
        }
        long remaining = deadlineNanos.get() - System.nanoTime();
        return remaining > 0L ? Duration.ofNanos(remaining) : Duration.ZERO;
    }

    Thread newHookThread() {
        return new Thread(this::onShutdownSignal, HOOK_THREAD_NAME);
    }

    /**
     * Shutdown hook entry point: triggers cooperative cancellation and waits for the export command
     * to finish flushing and closing within {@code shutdownTimeout + hookMargin}.
     */
    void onShutdownSignal() {
        if (stopRequested.compareAndSet(false, true)) {
            deadlineNanos.set(System.nanoTime() + shutdownTimeout.toNanos());
            logger.info("Shutdown signal received; stopping export gracefully (budget: {})...",
                    formatDuration(shutdownTimeout));
            Runnable pending = onStopListener.getAndSet(null);
            if (pending != null) {
                pending.run();
            }
        }
        long maxWaitNanos = shutdownTimeout.plus(hookMargin).toNanos();
        try {
            if (!completed.await(maxWaitNanos, TimeUnit.NANOSECONDS)) {
                String message = "Graceful shutdown timed out after " + formatDuration(shutdownTimeout)
                        + "; exiting with buffered data or cursor state possibly unfinished.";
                logger.warn(message);
                if (stderrReporter != null) {
                    stderrReporter.accept(message);
                }
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            logger.warn("Shutdown hook interrupted while waiting for export cleanup");
        }
    }

    /** Signals the shutdown hook that flushing and resource cleanup have completed. Idempotent. */
    void markCompleted() {
        completed.countDown();
    }

    static String formatDuration(Duration duration) {
        long millis = duration.toMillis();
        if (millis >= 1000L && millis % 1000L == 0L) {
            return (millis / 1000L) + "s";
        }
        return millis + "ms";
    }
}
