package com.onec.log.exporter.connection;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ConnectionManager")
class ConnectionManagerTest {

    private static final String TEST_CLIENT = "test-client";

    private ConnectionManager.Builder<String> defaultBuilder() {
        return ConnectionManager.<String>builder("test")
                .connectFactory(() -> TEST_CLIENT)
                .closeAction(_ -> {})
                .closedExceptionSupplier(() -> new IllegalStateException("closed"));
    }

    @Nested
    @DisplayName("Начальное состояние")
    class InitialState {

        @Test
        @DisplayName("Должен создаваться без клиента")
        void shouldStartWithoutClient() {
            var cm = defaultBuilder().build();
            assertNull(cm.getClient());
            assertFalse(cm.isClosed());
        }

        @Test
        @DisplayName("Должен принимать preConnectedClient")
        void shouldAcceptPreConnectedClient() {
            var cm = defaultBuilder()
                    .preConnectedClient("pre-connected")
                    .build();
            assertEquals("pre-connected", cm.getClient());
        }
    }

    @Nested
    @DisplayName("connectIfNeeded")
    class ConnectIfNeeded {

        @Test
        @DisplayName("Должен подключиться при первом вызове")
        void shouldConnectOnFirstCall() throws Exception {
            var cm = defaultBuilder().build();
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            assertEquals(TEST_CLIENT, cm.getClient());
        }

        @Test
        @DisplayName("Должен возвращать completedFuture если уже подключен")
        void shouldReturnImmediatelyIfAlreadyConnected() throws Exception {
            var cm = defaultBuilder()
                    .preConnectedClient("existing")
                    .build();

            CompletableFuture<Void> future = cm.connectIfNeeded();
            assertTrue(future.isDone());
            assertNull(future.get());
        }

        @Test
        @DisplayName("Должен возвращать failedFuture если закрыт")
        void shouldFailIfClosed() {
            var cm = defaultBuilder().build();
            cm.close();

            CompletableFuture<Void> future = cm.connectIfNeeded();
            assertTrue(future.isCompletedExceptionally());

            var ex = assertThrows(ExecutionException.class, future::get);
            assertInstanceOf(IllegalStateException.class, ex.getCause());
            assertEquals("closed", ex.getCause().getMessage());
        }

        @Test
        @DisplayName("Должен пробросить исключение из connectFactory")
        void shouldPropagateFactoryException() {
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> { throw new RuntimeException("connect failed"); })
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            CompletableFuture<Void> future = cm.connectIfNeeded();
            var ex = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            assertEquals("connect failed", ex.getCause().getMessage());
        }

        @Test
        @DisplayName("Должен подключиться при повторной попытке после неудачного connect")
        void shouldConnectOnRetryAfterFailedConnect() throws Exception {
            var callCount = new AtomicInteger(0);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> {
                        if (callCount.incrementAndGet() == 1) {
                            throw new RuntimeException("first attempt failed");
                        }
                        return TEST_CLIENT;
                    })
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            // First attempt should fail
            CompletableFuture<Void> firstAttempt = cm.connectIfNeeded();
            var ex = assertThrows(ExecutionException.class, () -> firstAttempt.get(5, TimeUnit.SECONDS));
            assertEquals("first attempt failed", ex.getCause().getMessage());
            assertNull(cm.getClient());

            // Second attempt should succeed
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            assertEquals(TEST_CLIENT, cm.getClient());
            assertEquals(2, callCount.get());
        }
    }

    @Nested
    @DisplayName("Double-checked locking")
    class DoubleCheckedLocking {

        @Test
        @DisplayName("Фабрика должна вызываться только один раз при конкурентных вызовах")
        void shouldCallFactoryOnlyOnce() throws Exception {
            var callCount = new AtomicInteger(0);
            var latch = new CountDownLatch(1);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> {
                        callCount.incrementAndGet();
                        try {
                            latch.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        return TEST_CLIENT;
                    })
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            // Start two concurrent connect attempts
            var f1 = cm.connectIfNeeded();
            var f2 = cm.connectIfNeeded();

            // Release the factory
            latch.countDown();

            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);

            assertEquals(1, callCount.get());
            assertEquals(TEST_CLIENT, cm.getClient());
        }
    }

    @Nested
    @DisplayName("reconnectOnFailure")
    class ReconnectOnFailure {

        @Test
        @DisplayName("Должен закрыть старого клиента и создать нового")
        void shouldCloseOldAndCreateNew() throws Exception {
            var closeCount = new AtomicInteger(0);
            var connectCount = new AtomicInteger(0);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> "client-" + connectCount.incrementAndGet())
                    .closeAction(_ -> closeCount.incrementAndGet())
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            assertEquals("client-1", cm.getClient());
            assertEquals(0, closeCount.get());

            cm.reconnectOnFailure();
            assertEquals("client-2", cm.getClient());
            assertEquals(1, closeCount.get());
        }

        @Test
        @DisplayName("Должен быть no-op если закрыт")
        void shouldBeNoOpIfClosed() {
            var connectCount = new AtomicInteger(0);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> "client-" + connectCount.incrementAndGet())
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            cm.close();
            cm.reconnectOnFailure();

            assertEquals(0, connectCount.get());
        }

        @Test
        @DisplayName("Должен работать без предварительного подключения")
        void shouldWorkWithoutPriorConnection() {
            var cm = defaultBuilder().build();

            cm.reconnectOnFailure();
            assertEquals(TEST_CLIENT, cm.getClient());
        }
    }

    @Nested
    @DisplayName("resetOnConnectionError")
    class ResetOnConnectionError {

        @Test
        @DisplayName("Должен сбросить клиент при connection error")
        void shouldResetOnConnectionError() {
            var closeCount = new AtomicInteger(0);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .closeAction(_ -> closeCount.incrementAndGet())
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .preConnectedClient("original")
                    .build();

            assertEquals("original", cm.getClient());

            cm.resetOnConnectionError(
                    new java.io.IOException("connection reset"),
                    ex -> ex instanceof java.io.IOException
            );

            assertNull(cm.getClient());
            assertEquals(1, closeCount.get());
        }

        @Test
        @DisplayName("Не должен сбрасывать при не-connection ошибке")
        void shouldNotResetOnNonConnectionError() {
            var cm = defaultBuilder()
                    .preConnectedClient("original")
                    .build();

            cm.resetOnConnectionError(
                    new IllegalArgumentException("bad arg"),
                    ex -> ex instanceof java.io.IOException
            );

            assertEquals("original", cm.getClient());
        }

        @Test
        @DisplayName("Должен разворачивать CompletionException")
        void shouldUnwrapCompletionException() {
            var closeCount = new AtomicInteger(0);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .closeAction(_ -> closeCount.incrementAndGet())
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .preConnectedClient("original")
                    .build();

            cm.resetOnConnectionError(
                    new CompletionException(new java.io.IOException("wrapped")),
                    ex -> ex instanceof java.io.IOException
            );

            assertNull(cm.getClient());
            assertEquals(1, closeCount.get());
        }
    }

    @Nested
    @DisplayName("close")
    class Close {

        @Test
        @DisplayName("Должен закрыть клиент и установить closed=true")
        void shouldCloseClientAndSetFlag() throws Exception {
            var closeCount = new AtomicInteger(0);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .closeAction(_ -> closeCount.incrementAndGet())
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            assertFalse(cm.isClosed());

            cm.close();
            assertTrue(cm.isClosed());
            assertNull(cm.getClient());
            assertEquals(1, closeCount.get());
        }

        @Test
        @DisplayName("Должен быть идемпотентным")
        void shouldBeIdempotent() {
            var closeCount = new AtomicInteger(0);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .closeAction(_ -> closeCount.incrementAndGet())
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .preConnectedClient("client")
                    .build();

            cm.close();
            cm.close();
            cm.close();

            assertTrue(cm.isClosed());
            assertEquals(1, closeCount.get());
        }

        @Test
        @DisplayName("Должен быть no-op без клиента")
        void shouldHandleNoClient() {
            var cm = defaultBuilder().build();

            assertDoesNotThrow(cm::close);
            assertTrue(cm.isClosed());
        }

        @Test
        @DisplayName("connectIfNeeded должен упасть после close")
        void connectIfNeededShouldFailAfterClose() {
            var cm = defaultBuilder().build();
            cm.close();

            var future = cm.connectIfNeeded();
            assertTrue(future.isCompletedExceptionally());
        }
    }

    @Nested
    @DisplayName("onConnected callback")
    class OnConnectedCallback {

        @Test
        @DisplayName("Должен вызвать onConnected при первом подключении")
        void shouldCallOnConnectedOnFirstConnect() throws Exception {
            var connectedClient = new AtomicReference<String>();

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .onConnected(connectedClient::set)
                    .build();

            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            assertEquals(TEST_CLIENT, connectedClient.get());
        }

        @Test
        @DisplayName("Должен вызвать onConnected при reconnect")
        void shouldCallOnConnectedOnReconnect() throws Exception {
            var callCount = new AtomicInteger(0);
            var connectCount = new AtomicInteger(0);

            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> "client-" + connectCount.incrementAndGet())
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .onConnected(_ -> callCount.incrementAndGet())
                    .build();

            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            assertEquals(1, callCount.get());

            cm.reconnectOnFailure();
            assertEquals(2, callCount.get());
        }

        @Test
        @DisplayName("Не должен вызывать onConnected для preConnectedClient")
        void shouldNotCallOnConnectedForPreConnectedClient() {
            var callCount = new AtomicInteger(0);

            var _ = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .onConnected(_ -> callCount.incrementAndGet())
                    .preConnectedClient("pre")
                    .build();

            // onConnected is NOT called for pre-connected client
            assertEquals(0, callCount.get());
        }
    }

    @Nested
    @DisplayName("asyncExecutor")
    class AsyncExecutor {

        @Test
        @DisplayName("Должен использовать кастомный executor")
        void shouldUseCustomExecutor() throws Exception {
            var executorThread = new AtomicReference<String>();

            try (var executor = Executors.newSingleThreadExecutor(r -> {
                var t = new Thread(r, "custom-thread");
                t.setDaemon(true);
                return t;
            })) {
                var cm = ConnectionManager.<String>builder("test")
                        .connectFactory(() -> {
                            executorThread.set(Thread.currentThread().getName());
                            return TEST_CLIENT;
                        })
                        .closeAction(_ -> {})
                        .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                        .asyncExecutor(executor)
                        .build();

                cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
                assertEquals("custom-thread", executorThread.get());
            }
        }
    }

    @Nested
    @DisplayName("Потокобезопасность")
    class ThreadSafety {

        @Test
        @DisplayName("Конкурентные close и connectIfNeeded не должны вызывать ошибки")
        void shouldHandleConcurrentCloseAndConnect() throws Exception {
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            int threadCount = 10;
            var startLatch = new CountDownLatch(threadCount);
            var doneLatch = new CountDownLatch(threadCount);

            try (var executor = Executors.newFixedThreadPool(threadCount)) {
                for (int i = 0; i < threadCount; i++) {
                    int idx = i;
                    executor.submit(() -> {
                        startLatch.countDown();
                        try {
                            startLatch.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }

                        if (idx == 0) {
                            cm.close();
                        } else {
                            try {
                                cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
                            } catch (Exception _) {
                                // Expected: some calls may fail due to close
                            }
                        }
                        doneLatch.countDown();
                    });
                }

                // No deadlock — all threads must finish within timeout
                assertTrue(doneLatch.await(10, TimeUnit.SECONDS), "Should not deadlock");
            }
        }
    }
}
