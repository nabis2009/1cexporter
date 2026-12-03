package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.retry.RetryExhaustedException;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Decorator over {@link EventLogWriter} providing graceful degradation via disk spill.
 *
 * <p>When the primary storage writer fails with any exception, this decorator transparently
 * redirects the batch to a {@link DiskSpillWriter} instead of failing the write; the write fails
 * only when the spill buffer does not accept the batch either (see {@code isSpillable}). A
 * {@link SpillReplayService} runs in the background to replay spilled data when storage recovers.
 *
 * <p>The decorator counts no loss. A batch neither the primary write nor the spill took is reported
 * by failing the write, and {@code EventLogExporter} accounts it: only the exporter knows whether the
 * cursor moves past the batch, and until it does the batch is not lost but re-read (ADR-0012).
 *
 * <p>If the primary writer also implements {@link EventLogPositionReader}, position
 * reading is delegated to it.
 *
 * @see DiskSpillWriter
 * @see SpillReplayService
 */
public final class FallbackEventLogWriter implements EventLogWriter, EventLogPositionReader,
        EventLogPositionWriter {

    /**
     * Headroom the drain leaves inside {@link CloseBudget#budgetMs()}.
     *
     * <p>The same budget is the deadline {@code EventLogExporter.joinWithinBudget} joins this close on.
     * Draining right up to it means the join expires <em>every</em> time, and the exporter logs
     * "Resource close did not finish — interrupting" on an otherwise healthy stop. The slack is a
     * margin against that deadline, not a reserve for {@code spillWriter.close()} (which is a flag
     * flip and needs nothing). It only bites when the budget is small: with the default 35s it leaves
     * the configured drain untouched, and with {@code shutdown.*} at zero — budget floored at 1s — it
     * is what keeps the stop quiet.
     */
    private static final long CLOSE_DRAIN_SLACK_MS = 250L;

    private final Logger logger;
    private final EventLogWriter primaryWriter;
    private final @Nullable EventLogPositionReader positionReader;
    private final @Nullable EventLogPositionWriter positionWriter;
    private final DiskSpillWriter spillWriter;
    private final SpillReplayService replayService;
    private final @Nullable ExportMetrics metrics;
    private final @Nullable String destination;
    private final CloseBudget closeBudget;
    /** Guards {@link #close()} against repeat entry — see the javadoc there. */
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ReentrantLock inFlightLock = new ReentrantLock();
    private final Condition inFlightIdle = inFlightLock.newCondition();
    /** Guarded by {@link #inFlightLock}. */
    private int inFlightWrites;

    /**
     * Creates a new fallback writer wrapping the primary storage.
     *
     * @param primaryWriter  the primary storage writer
     * @param spillWriter    the disk spill writer for buffering on failure
     * @param replayService  the service replaying spilled data
     */
    public FallbackEventLogWriter(EventLogWriter primaryWriter,
                                  DiskSpillWriter spillWriter,
                                  SpillReplayService replayService) {
        this(primaryWriter, spillWriter, replayService, null, null, null, CloseBudget.DEFAULTS);
    }

    /**
     * Creates a new fallback writer wrapping the primary storage with metrics.
     *
     * @param primaryWriter  the primary storage writer
     * @param spillWriter    the disk spill writer for buffering on failure
     * @param replayService  the service replaying spilled data
     * @param metrics        export metrics for the close drain; may be null
     * @param destination    storage backend name for metrics tagging; may be null
     */
    public FallbackEventLogWriter(EventLogWriter primaryWriter,
                                  DiskSpillWriter spillWriter,
                                  SpillReplayService replayService,
                                  @Nullable ExportMetrics metrics,
                                  @Nullable String destination) {
        this(primaryWriter, spillWriter, replayService, metrics, destination, null, CloseBudget.DEFAULTS);
    }

    /**
     * Creates a new fallback writer wrapping the primary storage with metrics and logger.
     *
     * @param primaryWriter  the primary storage writer
     * @param spillWriter    the disk spill writer for buffering on failure
     * @param replayService  the service replaying spilled data
     * @param metrics        export metrics for the close drain; may be null
     * @param destination    storage backend name for metrics tagging; may be null
     * @param logger         logger to use; if null, a default logger is created
     */
    public FallbackEventLogWriter(EventLogWriter primaryWriter,
                                  DiskSpillWriter spillWriter,
                                  SpillReplayService replayService,
                                  @Nullable ExportMetrics metrics,
                                  @Nullable String destination,
                                  @Nullable Logger logger) {
        this(primaryWriter, spillWriter, replayService, metrics, destination, logger, CloseBudget.DEFAULTS);
    }

    /**
     * Creates a new fallback writer with explicit close-time limits.
     *
     * @param primaryWriter  the primary storage writer
     * @param spillWriter    the disk spill writer for buffering on failure
     * @param replayService  the service replaying spilled data
     * @param metrics        export metrics for the close drain; may be null
     * @param destination    storage backend name for metrics tagging; may be null
     * @param logger         logger to use; if null, a default logger is created
     * @param closeBudget    time limits for {@link #close()}; see {@link CloseBudget}
     */
    public FallbackEventLogWriter(EventLogWriter primaryWriter,
                                  DiskSpillWriter spillWriter,
                                  SpillReplayService replayService,
                                  @Nullable ExportMetrics metrics,
                                  @Nullable String destination,
                                  @Nullable Logger logger,
                                  CloseBudget closeBudget) {
        this.primaryWriter = Objects.requireNonNull(primaryWriter, "primaryWriter must not be null");
        this.spillWriter = Objects.requireNonNull(spillWriter, "spillWriter must not be null");
        this.replayService = Objects.requireNonNull(replayService, "replayService must not be null");
        this.positionReader = primaryWriter instanceof EventLogPositionReader reader ? reader : null;
        this.positionWriter = primaryWriter instanceof EventLogPositionWriter pw ? pw : null;
        this.metrics = metrics;
        this.destination = destination;
        this.closeBudget = Objects.requireNonNull(closeBudget, "closeBudget must not be null");
        this.logger = logger != null ? logger : LoggerFactory.getLogger(FallbackEventLogWriter.class);
    }

    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
        beginWrite();
        boolean handedOff = false;
        try {
            CompletableFuture<Void> future;
            try {
                future = primaryWriter.writeEventLogDataAsync(entities);
            } catch (Exception e) {
                handleWriteFailure(entities, e);
                return CompletableFuture.completedFuture(null); // unreachable — handleWriteFailure always throws
            }
            // A side branch, not a stage of the result: it only tells replay that the storage takes
            // data (ADR-0008), and must neither delay the result nor turn into a failure of it.
            future.thenRun(replayService::recordAcceptance);
            // whenComplete is a stage below exceptionally, so it cannot run until handleWriteFailure has
            // returned or thrown — that is, until trySpillToDisk has fsynced. close() therefore never
            // races the very spill it is waiting for. It also leaves the exception unchanged: the action
            // returns normally, so the stage completes with the identical CompletionException instance.
            CompletableFuture<Void> result = future
                    .exceptionally(throwable -> {
                        handleWriteFailure(entities, throwable);
                        return null; // unreachable — handleWriteFailure always throws
                    })
                    .whenComplete((_, _) -> endWrite());
            handedOff = true;
            return result;
        } finally {
            // Reached only when the chain was never built: the synchronous throw above, or a primary
            // writer that returned null. Without it the counter leaks and close() would burn its whole
            // budget waiting for a write that is already over.
            if (!handedOff) {
                endWrite();
            }
        }
    }

    private void beginWrite() {
        inFlightLock.lock();
        try {
            inFlightWrites++;
        } finally {
            inFlightLock.unlock();
        }
    }

    /**
     * Runs on an arbitrary storage thread: nothing but the decrement and the signal happens under the
     * lock — no logging, no metrics, no I/O — so the lock stays leaf-level and cannot deadlock.
     */
    private void endWrite() {
        inFlightLock.lock();
        try {
            if (--inFlightWrites <= 0) {
                inFlightIdle.signalAll();
            }
        } finally {
            inFlightLock.unlock();
        }
    }

    @Override
    public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
        if (positionReader != null) {
            return positionReader.readEventLogPositionAsync();
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
        // Forward the gap-free watermark to the primary writer — this is the only path that persists
        // the cursor to storage. It is RPO-safe because the watermark never includes spilled batches:
        // the exporter holds back their dispatch sequence (see SpillWatermarkCoordinator) until the
        // SpillReplayService replays the file, so no position past un-replayed spill is ever passed here.
        if (positionWriter != null) {
            return positionWriter.saveEventLogPositionAsync(position);
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Attaches the per-session {@link SpillWatermarkCoordinator} to both sides of the spill path:
     * the writer, so every committed file is claimed before it becomes visible, and the replay
     * service, so replayed (and evicted) files advance the cursor watermark. See
     * {@code docs/design/spill-rpo.md}.
     *
     * <p>Order matters. On attach the writer is wired first: with replay wired first, a file could be
     * committed while the writer still had no listener, yet replay would already report its delivery
     * against the coordinator — the unclaimed-file window this coordinator exists to close. On detach
     * the order is reversed for the same reason.
     *
     * @param coordinator the coordinator, or {@code null} to detach
     */
    public void attachSpillCoordinator(@Nullable SpillWatermarkCoordinator coordinator) {
        if (coordinator == null) {
            replayService.setSpillWatermarkCoordinator(null);
            spillWriter.setCommitListener(null);
            return;
        }
        spillWriter.setCommitListener(coordinator.commitListener());
        replayService.setSpillWatermarkCoordinator(coordinator);
    }

    /**
     * Closes the replay service, the primary writer and the spill writer, aggregating failures.
     * Idempotent: repeat calls return immediately.
     *
     * <p>The guard brings this decorator to the same invariant as the storages it wraps
     * ({@code ClickHouseStorage}, {@code AbstractHttpStorage} and the others all guard their
     * {@code close()}). It does not fix a reachable defect today — every delegate below is
     * already idempotent on its own — but with spill enabled by default this decorator is the
     * outermost writer, so a non-idempotent resource added here later would break silently.
     *
     * <p>Unlike the storages, nothing is lost by not re-running a partially failed close: the
     * chain below already attempts every delegate and aggregates the failures, so each delegate
     * has had its {@code close()} either way.
     *
     * <p><strong>Order matters, and so does the wait between the last two steps.</strong> The spill
     * buffer is armed last, after the primary writer is closed and after outstanding writes have had
     * a bounded chance to settle. A write abandoned at the forced-shutdown deadline settles whenever
     * the storage finally answers, and its {@code exceptionally} stage then needs a spill buffer that
     * still accepts — closing the buffer first (as this method used to) guaranteed the batch was
     * not spilled (issue #38). Closing the primary first is what usually settles those
     * futures in the first place: a pool shutdown or a torn-down channel fails them immediately.
     *
     * <p>The wait is bounded and does <em>not</em> get its own budget: it spends what is left of the
     * exporter's close budget, which {@code EventLogExporter.closeResourcesInParallel} applies to this
     * whole call. When the budget is already gone — a long {@code SpillReplayService.close()} can eat
     * it on its own — the drain is skipped rather than added on top.
     *
     * <p>Known limitation, deliberate: {@code writeEventLogDataAsync} does not consult {@link #closed},
     * so a write <em>started</em> after the drain still increments the in-flight counter nobody will
     * wait for, and lands on a closed buffer. The exporter cannot claim a new batch by then —
     * {@code drainRemaining} takes batches through {@code queue.drainTo} under {@code dispatchLock} and
     * {@code discardRemainingQueue} has emptied the queue under that same lock — but a batch claimed
     * earlier can still reach the writer here, because {@code awaitTermination} may have expired. Such
     * a batch takes the same terminal path as a drain that ran out of budget: {@code SpillClosedException},
     * logged loudly and reported to the exporter as a failed write. Guarding the write path instead would
     * re-open issue #37 from the other side — see the note on {@link #trySpillToDisk}.
     */
    @Override
    public void close() throws Exception {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        long startNanos = System.nanoTime();
        Exception first = null;

        try {
            replayService.close();
        } catch (Exception e) {
            first = e;
        }

        try {
            primaryWriter.close();
        } catch (Exception e) {
            first = combine(first, e);
        }

        drainInFlightWrites(startNanos);

        try {
            spillWriter.close();
        } catch (Exception e) {
            first = combine(first, e);
        }

        if (first != null) {
            throw first;
        }
    }

    private static Exception combine(@Nullable Exception first, Exception next) {
        if (first == null) {
            return next;
        }
        first.addSuppressed(next);
        return first;
    }

    /** Why the drain stopped, for the reporting done outside {@link #inFlightLock}. */
    private enum DrainEnd { DONE, SKIPPED, EXPIRED, INTERRUPTED }

    /**
     * Waits for writes already handed to the primary storage to settle, so their {@code exceptionally}
     * stage can still reach an open spill buffer.
     *
     * <p>Never throws. A failure here would be aggregated by {@link #close()} and surface as a close
     * failure from a shutdown that actually worked — worse, it would skip {@code spillWriter.close()}
     * entirely, so even a broken meter registry must not escape.
     *
     * <p>Nothing but the wait happens under the lock: the outstanding count is copied out and the
     * logging and the metric run after it is released. Otherwise every storage thread finishing a write
     * would queue behind this method's logging, at the one moment the log is busiest anyway.
     *
     * @param startNanos the stamp taken on entry to {@link #close()}; the drain gets what is left of
     *                   {@link CloseBudget#budgetMs()} after the delegates closed above
     */
    private void drainInFlightWrites(long startNanos) {
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        long remainingBudgetMs = closeBudget.budgetMs() - elapsedMs - CLOSE_DRAIN_SLACK_MS;
        long drainMs = Math.min(closeBudget.drainTimeoutMs(), remainingBudgetMs);

        DrainEnd end;
        int outstanding;
        if (drainMs <= 0) {
            end = DrainEnd.SKIPPED;
            outstanding = inFlightCount();
        } else {
            inFlightLock.lock();
            try {
                long remainingNanos = TimeUnit.MILLISECONDS.toNanos(drainMs);
                while (inFlightWrites > 0 && remainingNanos > 0L) {
                    remainingNanos = inFlightIdle.awaitNanos(remainingNanos);
                }
                outstanding = inFlightWrites;
                end = outstanding > 0 ? DrainEnd.EXPIRED : DrainEnd.DONE;
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                outstanding = inFlightWrites; // still held: awaitNanos reacquires before throwing
                end = DrainEnd.INTERRUPTED;
            } finally {
                inFlightLock.unlock();
            }
        }

        reportDrainOutcome(end, outstanding, drainMs, elapsedMs);
    }

    private int inFlightCount() {
        inFlightLock.lock();
        try {
            return inFlightWrites;
        } finally {
            inFlightLock.unlock();
        }
    }

    /**
     * Reports how the drain ended, once the lock is released.
     *
     * <p>Silence is deliberate when nothing was outstanding: a drain that had no budget but also had no
     * writes to protect is a healthy stop behind a slow {@code SpillReplayService.close()}, and warning
     * about it would train operators to ignore the line that does matter. Conversely every end that
     * arms the buffer over live writes — expired, skipped or interrupted — moves the same counter,
     * because the consequence is identical: those batches can no longer be spilled.
     */
    private void reportDrainOutcome(DrainEnd end, int outstanding, long drainMs, long elapsedMs) {
        if (end == DrainEnd.DONE || outstanding == 0) {
            return;
        }
        try {
            if (metrics != null && destination != null) {
                metrics.recordSpillDrainTimeout(destination);
            }
            switch (end) {
                case SKIPPED -> logger.warn(
                        "Skipping the in-flight drain for {} with {} write(s) still in flight: the {}ms "
                                + "close budget was already spent ({}ms elapsed). Their batches can no "
                                + "longer be spilled — raise onec.log.shutdown.* or speed up spill replay.",
                        destination, outstanding, closeBudget.budgetMs(), elapsedMs);
                case EXPIRED -> logger.warn(
                        "Closing the spill buffer for {} with {} write(s) still in flight after {}ms{} — "
                                + "batches failing from now on can no longer be spilled. "
                                + "Raise onec.log.spill.close-drain-timeout-ms if this repeats.",
                        destination, outstanding, drainMs,
                        drainMs < closeBudget.drainTimeoutMs()
                                ? " (cut short by the " + closeBudget.budgetMs() + "ms close budget)"
                                : "");
                case INTERRUPTED -> logger.warn(
                        "Interrupted while draining {} in-flight write(s) for {} — closing the spill "
                                + "buffer now; batches settling after this point can no longer be spilled",
                        outstanding, destination);
                default -> { /* DONE handled above */ }
            }
        } catch (RuntimeException e) {
            // A broken meter registry or logger must not cost us spillWriter.close().
            logger.debug("Failed to report the in-flight drain outcome for {}", destination, e);
        }
    }

    /**
     * Returns the close-time limits this writer was built with.
     *
     * @return the configured budget; the drain's effective ceiling is derived from it at close time
     */
    public CloseBudget getCloseBudget() {
        return closeBudget;
    }

    /**
     * Returns the replay settings this writer's buffer runs with.
     *
     * @return the settings of the wrapped {@link SpillReplayService}
     */
    public SpillReplayService.Settings getReplaySettings() {
        return replayService.getSettings();
    }

    /**
     * Returns the primary writer being decorated.
     *
     * @return the primary event log writer
     */
    public EventLogWriter getPrimaryWriter() {
        return primaryWriter;
    }

    /**
     * Whether {@link #saveEventLogPositionAsync} actually persists anything.
     *
     * <p>This decorator implements {@link EventLogPositionWriter} unconditionally but only delegates
     * when the primary writer implements it too, silently succeeding otherwise. Callers that need to
     * know whether a cursor survives a restart — to tell "will be re-read" from "is gone" — therefore
     * cannot use an {@code instanceof} check on this class and must ask here.
     *
     * @return true when position saves reach the primary writer
     */
    public boolean persistsPosition() {
        return positionWriter != null;
    }

    private void handleWriteFailure(List<EventLogItem> entities, Throwable throwable) {
        Throwable cause = ExceptionUtils.unwrapCompletion(throwable);
        if (isSpillable(cause)) {
            Path spillFile = trySpillToDisk(entities, cause);
            if (spillFile != null) {
                throw new SpilledToBufferException(entities.size(), cause, spillFile);
            }
            // Non-retryable: storage write AND disk spill both failed terminally. The
            // exporter's retry layer must not re-attempt this batch — retrying would
            // re-run the already-failing primary write with backoff (throughput collapse
            // during an outage) and re-run the spill on every attempt. The exporter accounts the
            // batch, once, from this failure.
            throw new RetryExhaustedException("Storage write failed and spill to disk also failed, "
                    + entities.size() + " items not spilled", cause);
        } else {
            // No stack trace: the exporter fails the session on this Error, and the manager logs it with
            // the failure — or the exporter does, when the session was stopping (ADR-0013). A write that
            // settles after the exporter stopped waiting for it leaves only this line; a deterministic
            // Error shows again in the next session, in full.
            logger.error("Write failed with an Error, {} items not spilled: {}: {}", entities.size(),
                    cause.getClass().getSimpleName(), cause.getMessage());
            // Terminal: the cause is not spillable. Surfaced as RetryExhaustedException, symmetric with
            // the spill-fail branch above, so that the retry layer stops at once; it would also stop on
            // the Error itself now, but this keeps the decorator's outcome one type. The exporter takes
            // the Error out of this wrapper — RetryStrategy#reportedError looks through it — and fails
            // the session on it, leaving the batch for the next session to re-read (ADR-0013).
            throw new RetryExhaustedException("Unspillable write failure, "
                    + entities.size() + " items not spilled", cause);
        }
    }

    /**
     * Whether the batch goes to the spill buffer rather than failing the write terminally: every
     * {@link Exception} does.
     *
     * <p>The rule is that a batch the storage did not accept fails the write only when the spill buffer
     * does not accept it either (ADR-0007); whether it is then lost is the exporter's call (ADR-0012).
     * A closed list of exception types used to stand here, which made every storage responsible for
     * translating its failures into one of them; ClickHouse surfaced its ordinary outage as a raw
     * {@code SQLException} and lost every batch until its breaker opened (issue #109). Classifying
     * failures instead does not work: the ClickHouse driver reports every server error under one
     * SQLState, and a broken schema or a refused login is not a hopeless batch — the operator fixes it
     * and the replay delivers.
     *
     * <p>The price is the hopeless batch, one the storage will never accept because of its data: it
     * lands in the buffer and holds the cursor until replay has seen the storage reject it while
     * accepting other data often enough to quarantine it (ADR-0008) — or, with quarantine disabled,
     * until the TTL evicts it.
     *
     * <p>{@code StorageException.isRetryable()} has no say here. It means "do not repeat it now and do
     * not count it against the breaker", not "do not spill it" — HTTP storages spill their 4xx.
     *
     * <p>An {@link Error} is excluded: the JVM itself is failing, and writing to disk from inside it is
     * nothing to count on. The batch is not lost for that: the exporter fails the session on the Error
     * and does not confirm the batch, so the next session re-reads it (ADR-0013).
     */
    private static boolean isSpillable(Throwable cause) {
        return cause instanceof Exception;
    }

    /**
     * Writes the batch to the spill buffer, returning {@code null} when it did not get there.
     *
     * <p>{@code null} means a terminal drop, and {@link #handleWriteFailure} reports it to the
     * exporter as a non-retryable failure. Every failure of {@code spillWriter.write} must therefore
     * end up here rather than propagating: an exception escaping this method escapes
     * {@code writeEventLogDataAsync} too, without the log line that names the batch size, and as a
     * failure the exporter's retry layer may re-run, primary write included. Before the exporter
     * accounted these batches itself, the same escape was not even counted (issue #37).
     *
     * <p>Hence the catch-all: {@code write} declares only {@code IOException}, so
     * {@code RuntimeException} is the whole residual class of ways it can fail, and enumerating
     * subtypes would leave the hole open for the next one. {@link SpillClosedException} is split
     * out only to name the common case — a write racing the buffer's {@code close()} during
     * shutdown — in the log. It is deliberately that type and not its {@code IllegalStateException}
     * supertype: an unrelated {@code IllegalStateException} from deeper inside {@code write} would
     * otherwise be reported under the wrong cause, and without the stack trace that is the only
     * thing which would explain it.
     *
     * <p>Each branch logs the batch size because this is the only line that mentions it: the
     * spillable branch of {@code handleWriteFailure} does not log, and {@code classifyFailure} is
     * silent by design on this path. The exception chain deliberately keeps the <em>primary</em>
     * storage failure as its cause, so the spill-side reason lives in the log alone.
     */
    private @Nullable Path trySpillToDisk(List<EventLogItem> entities, Throwable cause) {
        MdcContextManager.setPhase("spill");
        try {
            Path spillFile;
            String storageReason = ExceptionUtils.describeFailure(cause);
            try {
                spillFile = spillWriter.write(entities);
            } catch (SpillBufferFullException e) {
                logger.error("Spill buffer full — dropping {} items (storage failure: {})",
                        e.getDroppedCount(), storageReason);
                return null;
            } catch (IOException e) {
                logger.error("Failed to spill {} items to disk: {}",
                        entities.size(), e.getMessage(), e);
                return null;
            } catch (SpillClosedException e) {
                // No stack trace: the type already pins the cause exactly, and during shutdown this
                // repeats for every in-flight batch — exactly when the log is noisiest already.
                logger.error("Spill buffer already closed — {} items not spilled (storage failure: {})",
                        entities.size(), storageReason);
                return null;
            } catch (RuntimeException e) {
                logger.error("Unexpected spill failure, {} items not spilled (storage failure: {})",
                        entities.size(), storageReason, e);
                return null;
            }

            logger.warn("Spilled {} items to disk due to storage failure: {}",
                    entities.size(), storageReason);
            return spillFile;
        } finally {
            MdcContextManager.clearPhase();
        }
    }
}
