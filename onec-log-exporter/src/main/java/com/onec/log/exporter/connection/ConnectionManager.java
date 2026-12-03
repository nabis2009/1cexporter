package com.onec.log.exporter.connection;

import com.onec.log.exporter.MdcContextManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Generic connection lifecycle manager with double-checked locking.
 *
 * <p>Manages lazy initialization in one shared connection attempt, reset of the client a call failed on,
 * and orderly close of a client connection. Thread-safe via {@link ReentrantLock}
 * and {@link AtomicReference}. Uses {@code ReentrantLock} instead of {@code synchronized}
 * to avoid pinning virtual threads to carrier threads (JEP 444).
 *
 * <p><strong>One connection attempt, shared (GitLab #122).</strong> The connect factory makes one
 * <em>connection attempt</em>: a single pass over the nodes, each node once, with no pauses. It does not
 * retry; retrying is up to whoever needs the connection — a storage's write, which counts a failed
 * attempt as a failed write attempt, the spill replay, the exporters manager. Whoever needs the connection
 * while an attempt is running gets that attempt's outcome instead of starting another. A caller that
 * failed on a client resets that client with {@link #resetClient}, not whatever client is current: by the
 * time a late failure arrives, another caller may already have connected anew.
 *
 * <p><strong>Closing cuts a connection attempt short (GitLab #114).</strong> An attempt can still take a
 * while: a node that accepts connections but does not answer holds it for the node's timeout.
 * {@link #close()} does not wait for it. It interrupts the attempt, fails everyone waiting for the
 * connection with the closed exception, and gives the attempt at most {@link #CONNECT_STOP_WAIT} to
 * actually stop. A client the attempt still manages to create is closed by the connecting thread itself.
 *
 * <p>This works because the attempt runs only on threads this manager starts. Those are the only threads
 * {@code close()} ever interrupts. The caller's thread is not the manager's to interrupt: for a storage it
 * is the exporter's writer thread, and the exporter takes an interrupt there as an order to stop. The
 * interrupt ends the write — failed, and then spilled or lost like any failed write, or abandoned if it
 * cut the exporter's own wait short — and the writer thread leaves its loop for good
 * ({@code EventLogExporter}'s {@code WriterTask}). Outside the exporter's own shutdown, the session fails
 * on that (ADR-0013).
 *
 * <p>Usage:
 * <pre>{@code
 * ConnectionManager<MyClient> cm = ConnectionManager.<MyClient>builder("my-service")
 *     .connectFactory(() -> MyClientFactory.connect(...))
 *     .closeAction(client -> client.close())
 *     .closedExceptionSupplier(() -> new MyException("closed"))
 *     .build();
 *
 * cm.connectIfNeeded()
 *   .thenCompose(v -> cm.getClient().doSomething());
 * }</pre>
 *
 * @param <T> the type of client managed by this manager
 */
public class ConnectionManager<T> implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ConnectionManager.class);

    /**
     * How long {@link #close()} waits for an interrupted connection attempt to stop.
     *
     * <p>Every connect factory in this module checks for interruption between nodes, and its pings are
     * interruptible, so an interrupted attempt normally stops at once. The bound matters only for a client
     * library that ignores the interrupt in the middle of a node: without it the close would wait for that
     * node's own timeout, up to {@code maxRetryTimeout}, which is nearly the whole close budget of an
     * exporter.
     */
    static final Duration CONNECT_STOP_WAIT = Duration.ofSeconds(5);

    private final AtomicReference<T> client = new AtomicReference<>();
    private final ReentrantLock connectionLock = new ReentrantLock();
    /** Guards {@link #attempt}: whoever needs the connection either joins it or starts the next one. */
    private final ReentrantLock attemptLock = new ReentrantLock();
    /** The latest connection attempt; a done one is history, and the next caller starts anew. */
    private CompletableFuture<Void> attempt;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CountDownLatch closeSignal = new CountDownLatch(1);
    private final Set<ConnectTask> connectTasks = ConcurrentHashMap.newKeySet();

    private final Supplier<T> connectFactory;
    private final Consumer<T> closeAction;
    private final Consumer<T> onConnected;
    private final Supplier<RuntimeException> closedExceptionSupplier;
    private final Executor asyncExecutor;
    private final boolean ownsExecutor;
    private final boolean propagateMdc;
    private final String name;

    private ConnectionManager(Builder<T> builder) {
        this.connectFactory = Objects.requireNonNull(builder.connectFactory, "connectFactory");
        this.closeAction = Objects.requireNonNull(builder.closeAction, "closeAction");
        this.onConnected = builder.onConnected;
        this.closedExceptionSupplier = Objects.requireNonNull(builder.closedExceptionSupplier, "closedExceptionSupplier");
        this.ownsExecutor = (builder.asyncExecutor == null);
        this.asyncExecutor = ownsExecutor ? Executors.newVirtualThreadPerTaskExecutor() : builder.asyncExecutor;
        this.propagateMdc = builder.propagateMdc;
        this.name = builder.name != null ? builder.name : "ConnectionManager";

        if (builder.preConnectedClient != null) {
            this.client.set(builder.preConnectedClient);
        }
    }

    public static <T> Builder<T> builder(String name) {
        return new Builder<>(name);
    }

    /**
     * Ensures a connection is established. Returns immediately if already connected.
     *
     * <p>Otherwise makes one connection attempt, asynchronously, or joins the one already running: callers
     * that need the connection at the same time share one attempt and its outcome (GitLab #122). A failed
     * attempt is not retried here; the next call after it starts a new one.
     *
     * @return a future of its own for each caller — completing or timing it out leaves the shared attempt
     *         alone. It completes when a connection is available, fails with the attempt's failure, and
     *         fails with the closed exception as soon as the manager is closed, without waiting for the
     *         attempt
     */
    public CompletableFuture<Void> connectIfNeeded() {
        if (closed.get()) {
            return CompletableFuture.failedFuture(closedExceptionSupplier.get());
        }
        if (client.get() != null) {
            return CompletableFuture.completedFuture(null);
        }
        attemptLock.lock();
        try {
            if (attempt == null || attempt.isDone()) {
                attempt = startConnectTask(this::connectSync);
            }
            return attempt.copy();
        } finally {
            attemptLock.unlock();
        }
    }

    /**
     * Returns the current client, or {@code null} if not connected.
     */
    public T getClient() {
        return client.get();
    }

    /**
     * Returns whether this connection manager has been closed.
     */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Waits out a caller's pause, cut short if this manager is closed.
     *
     * <p>For a pause between a caller's own retries. {@link #close()} never interrupts the caller's thread
     * (see the class javadoc), so a pause taken with {@code Thread.sleep} learns of the close only when it
     * ends.
     *
     * @param pause how long to wait
     * @return whether the manager is closed; {@code true} at once if it is closed already, even to an
     *         interrupted caller, whose interrupt status is left set
     * @throws InterruptedException if the caller is interrupted on entry or while it waits
     */
    public boolean awaitClose(Duration pause) throws InterruptedException {
        if (closed.get()) {
            return true;
        }
        return closeSignal.await(pause.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * Waits out a pause in a caller's asynchronous retry chain, cut short if this manager is closed: the
     * asynchronous {@link #awaitClose}.
     *
     * <p>The pause always ends: with success once it is over, or with the closed exception as soon as the
     * manager is closed. No branch depends on whether a closed executor still takes a task (GitLab #123).
     * A storage closes its executor right after this manager, and a pause scheduled on that executor never
     * ended: the timer's task was rejected, and the writer waiting for the chain hung for good.
     *
     * <p>The pause waits on a virtual thread of its own. A stage chained to the returned future without an
     * executor runs on that thread, or on the caller's if the pause has already ended, so the step after
     * the pause does not wait for an executor to take it either. The pause thread is not a
     * connection thread: {@link #close()} wakes it, it does not interrupt it.
     *
     * @param pause how long to wait
     * @return a future that completes once the pause is over, or fails with the closed exception if the
     *         manager is closed before then; failed at once if it is closed already
     */
    public CompletableFuture<Void> pause(Duration pause) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(closedExceptionSupplier.get());
        }
        return CompletableFuture.runAsync(() -> waitOutPause(pause),
                task -> Thread.ofVirtual().name(name + "-pause").start(task));
    }

    /** The body of {@link #pause}, on the pause's own thread. */
    private void waitOutPause(Duration pause) {
        try {
            // close() sets the flag before it releases the signal: a pause running out in between
            // still ends with the closed exception.
            if (closeSignal.await(pause.toNanos(), TimeUnit.NANOSECONDS) || closed.get()) {
                throw closedExceptionSupplier.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interruptedWhileWaitingFor("the end of a pause", e);
        }
    }

    /**
     * Closes the current connection and waits for a connection attempt, joining one already running.
     * No-op if already closed.
     *
     * <p>The attempt runs on a thread of this manager, not on the caller's (see the class javadoc). The
     * wait is interruptible: an interrupted caller stops waiting, with its interrupt status restored, while
     * the attempt goes on for whoever else needs the connection.
     *
     * @throws RuntimeException the connect failure; the closed exception if the manager is closed
     *                          while the caller waits; {@link IllegalStateException} if the caller is
     *                          interrupted while it waits
     * @deprecated since 2.9.0, scheduled for removal in 3.0. It closes whatever client is current, possibly
     * one another caller has just connected (GitLab #122). Reset the client the call failed on with
     * {@link #resetClient} and let the next {@link #connectIfNeeded()} connect.
     */
    @Deprecated(since = "2.9.0", forRemoval = true)
    public void reconnectOnFailure() {
        if (closed.get()) {
            return;
        }
        T current = client.get();
        if (current != null) {
            resetClient(current);
        }
        awaitInterruptibly(connectIfNeeded());
    }

    /**
     * Resets the client a call has failed on, so the next {@link #connectIfNeeded()} makes a new
     * connection attempt — if that client is still the current one (GitLab #122).
     *
     * <p>Only the failed client is reset, never whatever client is current. Several callers can fail on the
     * same client, and the late one may arrive after another has already connected anew: closing that
     * fresh client would fail its calls for nothing and, for a circuit breaker's trial call, reopen the
     * breaker.
     *
     * <p>Closing the client runs on the caller's thread. A failure to close it is logged, not thrown: the
     * client is out of use either way, and the caller is busy with its own failure.
     *
     * @param failedClient the client the call failed on
     * @return whether it was still the current client and is now closed
     */
    public boolean resetClient(T failedClient) {
        Objects.requireNonNull(failedClient, "failedClient");
        if (!client.compareAndSet(failedClient, null)) {
            return false;
        }
        log.debug("[{}] Client reset after a failed call; the next call connects anew", name);
        try {
            closeAction.accept(failedClient);
        } catch (RuntimeException e) {
            log.warn("[{}] Failed to close the reset client: {}", name, e.getMessage());
        }
        return true;
    }

    /**
     * Resets the client a call has failed on, if the failure is a connection error and that client is still
     * the current one: {@link #resetClient} for a connection error only.
     *
     * @param failedClient      the client the call failed on
     * @param ex                the exception to inspect
     * @param isConnectionError predicate to determine if the error is connection-related
     */
    public void resetOnConnectionError(T failedClient, Throwable ex, Predicate<Throwable> isConnectionError) {
        Throwable cause = ex instanceof CompletionException ? ex.getCause() : ex;
        if (isConnectionError.test(cause) && resetClient(failedClient)) {
            log.warn("[{}] Connection error detected, client reset: {}", name, cause.getMessage());
        }
    }

    /**
     * Resets the connection if the given exception is a connection error,
     * so the next call to {@link #connectIfNeeded()} triggers a fresh reconnect.
     *
     * @param ex                the exception to inspect
     * @param isConnectionError predicate to determine if the error is connection-related
     * @deprecated since 2.9.0, scheduled for removal in 3.0. It resets whatever client is current, possibly
     * one another caller has just connected (GitLab #122). Use
     * {@link #resetOnConnectionError(Object, Throwable, Predicate)} with the client the call failed on.
     */
    @Deprecated(since = "2.9.0", forRemoval = true)
    public void resetOnConnectionError(Throwable ex, Predicate<Throwable> isConnectionError) {
        Throwable cause = ex instanceof CompletionException ? ex.getCause() : ex;
        if (isConnectionError.test(cause)) {
            log.warn("[{}] Connection error detected, resetting client: {}", name, cause.getMessage());
            connectionLock.lock();
            try {
                closeClient();
            } finally {
                connectionLock.unlock();
            }
        }
    }

    /**
     * Logs a failed connection to one node: at WARN, or at DEBUG if the connection attempt is interrupted.
     *
     * <p>For connect factories. A connection attempt is interrupted by {@link #close()} (see the class
     * javadoc) or, on an executor passed to the builder, by the owner of that executor shutting it down
     * with {@code shutdownNow()}. Either way its owner is going away, so a node the interrupt cut short
     * is a shutdown, not a failure to report.
     *
     * @param logger  the connect factory's logger
     * @param target  the node of the attempt, safe to log
     * @param failure why the attempt failed
     */
    public static void logFailedConnectAttempt(Logger logger, String target, Exception failure) {
        if (Thread.currentThread().isInterrupted()) {
            logger.debug("Connection attempt to {} interrupted: {}", target, failure.getMessage());
        } else {
            logger.warn("Failed to connect to {}: {}", target, failure.getMessage());
        }
    }

    /**
     * Closes the current client and stops a connection attempt that is still running.
     *
     * <p>Does not take the connection lock: a connection attempt holds it for its whole length. Instead
     * the attempt is interrupted, its waiters are failed with the closed exception right away, and the
     * close waits at most {@link #CONNECT_STOP_WAIT} for the attempt to stop. An attempt still running
     * after that is reported in a WARN; it closes the client it may create on its own. Callers pausing in
     * {@link #awaitClose} wake up at once, and a {@link #pause} still running fails with the closed
     * exception.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        closeSignal.countDown();
        List<ConnectTask> running = new ArrayList<>();
        for (ConnectTask task : connectTasks) {
            if (task.cancel()) {
                running.add(task);
            }
        }
        try {
            closeClient();
        } finally {
            awaitStopped(running);
            // shutdown(), not close(): close() would wait, without a bound, for an attempt that ignored
            // the interrupt — the very wait awaitStopped has just bounded.
            if (ownsExecutor && asyncExecutor instanceof ExecutorService executorService) {
                executorService.shutdown();
            }
        }
    }

    private CompletableFuture<Void> startConnectTask(Runnable work) {
        ConnectTask task = new ConnectTask(work);
        connectTasks.add(task);
        if (closed.get()) {
            // close() may have gone through connectTasks before this task was added.
            task.cancel();
            connectTasks.remove(task);
            return task.result;
        }
        CompletableFuture<Void> run;
        try {
            run = propagateMdc
                    ? MdcContextManager.runWithMdc(task, asyncExecutor)
                    : CompletableFuture.runAsync(task, asyncExecutor);
        } catch (RejectedExecutionException e) {
            connectTasks.remove(task);
            task.result.completeExceptionally(closed.get() ? closedExceptionSupplier.get() : e);
            return task.result;
        }
        run.whenComplete((_, failure) -> {
            if (failure == null) {
                task.result.complete(null);
            } else {
                task.result.completeExceptionally(failure);
            }
        });
        return task.result;
    }

    private void connectSync() {
        if (client.get() != null) {
            return;
        }

        lockForConnect();
        try {
            throwIfClosed();
            if (client.get() != null) {
                return;
            }
            applyConnectedClient();
        } finally {
            connectionLock.unlock();
        }
    }

    /**
     * Takes the connection lock interruptibly: an attempt queued behind a reset that holds the lock leaves
     * at once when {@link #close()} interrupts it, instead of waiting for the lock.
     */
    private void lockForConnect() {
        try {
            connectionLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interruptedWhileWaitingFor("the connection lock", e);
        }
    }

    private void throwIfClosed() {
        if (closed.get()) {
            throw closedExceptionSupplier.get();
        }
    }

    private void applyConnectedClient() {
        T newClient = Objects.requireNonNull(connectFactory.get(), "connectFactory returned null");
        client.set(newClient);
        // close() sets the flag before it takes the client out, and this check runs after the client is
        // stored, so at least one of the two sees the other. Whichever takes the client out of the field
        // closes it, so a client created while close() ran is closed exactly once. A close() that comes
        // later, during onConnected, takes the client out itself.
        if (closed.get()) {
            closeClient();
            throw closedExceptionSupplier.get();
        }
        if (onConnected != null) {
            try {
                onConnected.accept(newClient);
            } catch (Exception e) {
                // close() may have taken the client out already; then it has closed it, too.
                if (client.compareAndSet(newClient, null)) {
                    try {
                        closeAction.accept(newClient);
                    } catch (Exception closeFailure) {
                        // Never let cleanup bury the real cause. Without this, a closeAction that also
                        // throws replaced the failed handshake/health-check in the stack trace, and the
                        // operator saw "could not close client" instead of why the connection was rejected.
                        e.addSuppressed(closeFailure);
                    }
                }
                throw e;
            }
        }
    }

    private void closeClient() {
        T old = client.getAndSet(null);
        if (old != null) {
            closeAction.accept(old);
        }
    }

    private void awaitInterruptibly(CompletableFuture<Void> future) {
        try {
            future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interruptedWhileWaitingFor("reconnect", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new CompletionException(cause);
        }
    }

    /** The exception to throw for a wait the interrupt ended; the caller restores the interrupt status. */
    private IllegalStateException interruptedWhileWaitingFor(String what, InterruptedException e) {
        return new IllegalStateException("[" + name + "] Interrupted while waiting for " + what, e);
    }

    private void awaitStopped(List<ConnectTask> running) {
        long deadline = System.nanoTime() + CONNECT_STOP_WAIT.toNanos();
        for (ConnectTask task : running) {
            try {
                if (!task.stopped.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    log.warn("[{}] Connection attempt did not stop within {} s after close; "
                                    + "a client it still creates will be closed on the spot",
                            name, CONNECT_STOP_WAIT.toSeconds());
                    return;
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * One connection attempt on a thread of this manager — the only kind of thread {@link #close()}
     * interrupts.
     *
     * <p>The interrupt is delivered and the runner released under one lock, so {@link #cancel()} never
     * reaches a thread that has already left the task: on a pooled executor that thread would carry the
     * interrupt into someone else's work.
     */
    private final class ConnectTask implements Runnable {

        private final Runnable work;
        private final CompletableFuture<Void> result = new CompletableFuture<>();
        private final CountDownLatch stopped = new CountDownLatch(1);
        private final ReentrantLock runnerLock = new ReentrantLock();
        private Thread runner;
        private boolean cancelled;

        private ConnectTask(Runnable work) {
            this.work = work;
        }

        @Override
        public void run() {
            try {
                enter();
                try {
                    work.run();
                } finally {
                    leave();
                }
            } finally {
                connectTasks.remove(this);
                stopped.countDown();
            }
        }

        private void enter() {
            runnerLock.lock();
            try {
                if (cancelled) {
                    throw closedExceptionSupplier.get();
                }
                runner = Thread.currentThread();
            } finally {
                runnerLock.unlock();
            }
        }

        private void leave() {
            runnerLock.lock();
            try {
                runner = null;
                if (cancelled) {
                    // The interrupt was ours; it must not outlive the task on a pooled executor thread.
                    Thread.interrupted();
                }
            } finally {
                runnerLock.unlock();
            }
        }

        /**
         * Interrupts the attempt if it is running and fails its waiters with the closed exception.
         *
         * @return whether the attempt was running, i.e. whether there is a thread to wait for
         */
        private boolean cancel() {
            result.completeExceptionally(new CompletionException(closedExceptionSupplier.get()));
            boolean running;
            runnerLock.lock();
            try {
                cancelled = true;
                running = runner != null;
                if (running) {
                    runner.interrupt();
                }
            } finally {
                runnerLock.unlock();
            }
            return running;
        }
    }

    public static final class Builder<T> {

        private final String name;
        private Supplier<T> connectFactory;
        private Consumer<T> closeAction;
        private Consumer<T> onConnected;
        private Supplier<RuntimeException> closedExceptionSupplier;
        private Executor asyncExecutor;
        private boolean propagateMdc;
        private T preConnectedClient;

        private Builder(String name) {
            this.name = name;
        }

        public Builder<T> connectFactory(Supplier<T> connectFactory) {
            this.connectFactory = connectFactory;
            return this;
        }

        public Builder<T> closeAction(Consumer<T> closeAction) {
            this.closeAction = closeAction;
            return this;
        }

        /**
         * Sets a callback invoked immediately after a new client is created and stored.
         *
         * <p><strong>Warning:</strong> the callback executes under the connection lock.
         * It must not throw unchecked exceptions; if it does, the client will be rolled back
         * (closed and set to {@code null}) and the exception will propagate to the caller.
         * Long-running operations inside the callback will block other threads waiting
         * for the connection lock.
         *
         * @param onConnected callback receiving the newly created client
         * @return this builder
         */
        public Builder<T> onConnected(Consumer<T> onConnected) {
            this.onConnected = onConnected;
            return this;
        }

        public Builder<T> closedExceptionSupplier(Supplier<RuntimeException> closedExceptionSupplier) {
            this.closedExceptionSupplier = closedExceptionSupplier;
            return this;
        }

        public Builder<T> asyncExecutor(Executor asyncExecutor) {
            this.asyncExecutor = asyncExecutor;
            return this;
        }

        public Builder<T> propagateMdc(boolean propagateMdc) {
            this.propagateMdc = propagateMdc;
            return this;
        }

        public Builder<T> preConnectedClient(T preConnectedClient) {
            this.preConnectedClient = preConnectedClient;
            return this;
        }

        public ConnectionManager<T> build() {
            return new ConnectionManager<>(this);
        }
    }
}
