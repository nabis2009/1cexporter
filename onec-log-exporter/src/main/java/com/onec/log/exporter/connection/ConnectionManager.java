package com.onec.log.exporter.connection;

import com.onec.log.exporter.MdcContextManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Generic connection lifecycle manager with double-checked locking.
 *
 * <p>Manages lazy initialization, reconnection on failure, error-triggered reset,
 * and orderly close of a client connection. Thread-safe via {@link ReentrantLock}
 * and {@link AtomicReference}. Uses {@code ReentrantLock} instead of {@code synchronized}
 * to avoid pinning virtual threads to carrier threads (JEP 444).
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

    private final AtomicReference<T> client = new AtomicReference<>();
    private final ReentrantLock connectionLock = new ReentrantLock();
    private volatile boolean closed;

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
     * Connects asynchronously if not yet connected.
     *
     * @return a future that completes when a connection is available
     */
    public CompletableFuture<Void> connectIfNeeded() {
        if (closed) {
            return CompletableFuture.failedFuture(closedExceptionSupplier.get());
        }
        if (client.get() != null) {
            return CompletableFuture.completedFuture(null);
        }
        return connectAsync();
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
        return closed;
    }

    /**
     * Closes the current connection and establishes a new one.
     * No-op if already closed.
     */
    public void reconnectOnFailure() {
        connectionLock.lock();
        try {
            if (closed) {
                return;
            }
            closeClient();
            applyConnectedClient();
        } finally {
            connectionLock.unlock();
        }
    }

    /**
     * Resets the connection if the given exception is a connection error,
     * so the next call to {@link #connectIfNeeded()} triggers a fresh reconnect.
     *
     * @param ex                the exception to inspect
     * @param isConnectionError predicate to determine if the error is connection-related
     */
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

    @Override
    public void close() {
        connectionLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            closeClient();
        } finally {
            connectionLock.unlock();
        }
        if (ownsExecutor && asyncExecutor instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                log.debug("[{}] Failed to close owned executor: {}", name, e.getMessage());
            }
        }
    }

    private CompletableFuture<Void> connectAsync() {
        if (propagateMdc) {
            return MdcContextManager.runWithMdc(this::connectSync, asyncExecutor);
        }
        return CompletableFuture.runAsync(this::connectSync, asyncExecutor);
    }

    private void connectSync() {
        if (client.get() != null) {
            return;
        }

        connectionLock.lock();
        try {
            if (closed) {
                throw closedExceptionSupplier.get();
            }
            if (client.get() != null) {
                return;
            }
            applyConnectedClient();
        } finally {
            connectionLock.unlock();
        }
    }

    private void applyConnectedClient() {
        T newClient = Objects.requireNonNull(connectFactory.get(), "connectFactory returned null");
        client.set(newClient);
        if (onConnected != null) {
            try {
                onConnected.accept(newClient);
            } catch (Exception e) {
                client.set(null);
                closeAction.accept(newClient);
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
