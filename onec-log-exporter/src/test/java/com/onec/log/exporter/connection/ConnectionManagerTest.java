package com.onec.log.exporter.connection;

import ch.qos.logback.classic.Level;
import com.onec.log.testkit.CapturedLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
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
        @DisplayName("Должен сохранить причину отказа onConnected, если closeAction тоже упал")
        void shouldKeepOnConnectedCauseWhenCloseAlsoFails() {
            // Реальная причина — упавший health-check в onConnected. Раньше незащищённый
            // closeAction.accept затирал её своим исключением, и оператор видел «не смог закрыть
            // клиента» вместо того, почему соединение забраковано.
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .onConnected(_ -> { throw new IllegalStateException("health check failed"); })
                    .closeAction(_ -> { throw new RuntimeException("close failed"); })
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            CompletableFuture<Void> future = cm.connectIfNeeded();
            var ex = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));

            assertEquals("health check failed", ex.getCause().getMessage(),
                    "наружу должна идти исходная причина, а не отказ закрытия");
            assertEquals(1, ex.getCause().getSuppressed().length);
            assertEquals("close failed", ex.getCause().getSuppressed()[0].getMessage(),
                    "отказ закрытия не теряется — он подавлен, а не выброшен");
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
    @SuppressWarnings("removal") // exercises deprecated-for-removal reconnectOnFailure (removed in 3.0)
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
    @SuppressWarnings("removal") // exercises deprecated-for-removal resetOnConnectionError (removed in 3.0)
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

    /**
     * GitLab #122: подключение — одна попытка, и все, кому подключение нужно, пока она идёт, получают её итог.
     * Прежде каждый ожидающий заводил свою задачу подключения: вторая ждала блокировку первой и, если та не
     * подключилась, прогоняла фабрику заново — запись и replay во время сбоя делали два полных цикла подряд.
     */
    @Nested
    @DisplayName("Общая попытка подключения (#122)")
    class SharedAttempt {

        @Test
        @DisplayName("Пришедший во время неудачной попытки получает её итог: фабрика вызвана один раз")
        void waiterJoinsFailedAttempt() throws Exception {
            var calls = new AtomicInteger();
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> {
                        calls.incrementAndGet();
                        started.countDown();
                        CloseDuringConnect.awaitUninterruptibly(release);
                        throw new IllegalStateException("no node answers");
                    })
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            var first = cm.connectIfNeeded();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var second = cm.connectIfNeeded();
            release.countDown();

            for (var waiting : List.of(first, second)) {
                var ex = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
                assertEquals("no node answers", ex.getCause().getMessage(), "итог общей попытки");
            }
            assertEquals(1, calls.get(), "ожидающие поделили одну попытку подключения");
        }

        @Test
        @DisplayName("Вызов после неудачной попытки начинает новую: повторяет тот, кому нужно подключение")
        void callAfterFailedAttemptStartsNewOne() {
            var calls = new AtomicInteger();
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> {
                        calls.incrementAndGet();
                        throw new IllegalStateException("no node answers");
                    })
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            assertThrows(ExecutionException.class, () -> cm.connectIfNeeded().get(5, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class, () -> cm.connectIfNeeded().get(5, TimeUnit.SECONDS));

            assertEquals(2, calls.get(), "попытка не повторяется сама, а следующий вызов начинает новую");
        }

        @Test
        @DisplayName("Таймаут одного ожидающего не трогает общую попытку: остальные получают подключение")
        void waiterTimeoutLeavesSharedAttemptAlone() throws Exception {
            var calls = new AtomicInteger();
            var release = new CountDownLatch(1);
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> {
                        calls.incrementAndGet();
                        CloseDuringConnect.awaitUninterruptibly(release);
                        return TEST_CLIENT;
                    })
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            // Так ждёт чтение курсора экспортёра: со своим таймаутом.
            var impatient = cm.connectIfNeeded().orTimeout(50, TimeUnit.MILLISECONDS);
            var patient = cm.connectIfNeeded();
            var ex = assertThrows(ExecutionException.class, () -> impatient.get(5, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, ex.getCause());
            release.countDown();

            patient.get(5, TimeUnit.SECONDS);
            assertEquals(TEST_CLIENT, cm.getClient());
            assertEquals(1, calls.get());
        }
    }

    /**
     * GitLab #122: вызов, упавший на клиенте, сбрасывает этот клиент, а не текущий. На одном клиенте падают
     * несколько вызовов, и поздний может прийти, когда другой уже подключился заново.
     */
    @Nested
    @DisplayName("resetClient (#122)")
    class ResetClient {

        private final AtomicInteger connects = new AtomicInteger();
        private final List<String> closed = new CopyOnWriteArrayList<>();

        private ConnectionManager<String> manager() {
            return ConnectionManager.<String>builder("test")
                    .connectFactory(() -> "client-" + connects.incrementAndGet())
                    .closeAction(closed::add)
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();
        }

        @Test
        @DisplayName("Сбрасывает клиента, на котором упал вызов: тот закрыт, следующий вызов подключается заново")
        void resetsFailedClient() throws Exception {
            var cm = manager();
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            String failed = cm.getClient();

            assertTrue(cm.resetClient(failed));

            assertNull(cm.getClient());
            assertEquals(List.of("client-1"), closed);
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            assertEquals("client-2", cm.getClient());
        }

        @Test
        @DisplayName("Запоздавший сброс прежнего клиента не трогает нового, подключённого другим вызовом")
        void lateResetLeavesFreshClient() throws Exception {
            var cm = manager();
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            String failed = cm.getClient();
            // Два вызова упали на одном клиенте. Первый сбросил его, и следующая попытка подключилась заново.
            assertTrue(cm.resetClient(failed));
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            String fresh = cm.getClient();

            assertFalse(cm.resetClient(failed), "второй сбрасывает свой клиент, а того уже нет");

            assertSame(fresh, cm.getClient(), "новый клиент на месте");
            assertEquals(List.of("client-1"), closed, "закрыт только упавший клиент, и один раз");
        }

        @Test
        @DisplayName("Отказ закрыть сброшенного клиента не бросается вызывающему")
        void closeFailureIsNotThrown() throws Exception {
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .closeAction(_ -> {
                        throw new IllegalStateException("cannot close");
                    })
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);

            assertTrue(cm.resetClient(cm.getClient()));
            assertNull(cm.getClient());
        }

        @Test
        @DisplayName("resetOnConnectionError со своим клиентом: только при ошибке соединения и только свой")
        void resetOnConnectionErrorTakesFailedClient() throws Exception {
            var cm = manager();
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            String failed = cm.getClient();

            cm.resetOnConnectionError(failed, new IllegalArgumentException("bad query"),
                    ex -> ex instanceof java.io.IOException);
            assertSame(failed, cm.getClient(), "не ошибка соединения — клиент остаётся");

            cm.resetOnConnectionError(failed, new CompletionException(new java.io.IOException("reset")),
                    ex -> ex instanceof java.io.IOException);
            assertNull(cm.getClient(), "ошибка соединения сбрасывает клиента, на котором упал вызов");

            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);
            cm.resetOnConnectionError(failed, new java.io.IOException("late"),
                    ex -> ex instanceof java.io.IOException);
            assertEquals("client-2", cm.getClient(), "запоздавшая ошибка прежнего клиента нового не трогает");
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

    /**
     * GitLab #114: закрытие не ждёт цикл подключения, а обрывает его. Каждый тест здесь красный на
     * прежнем {@code ConnectionManager}, где {@code close()} брал ту же блокировку, что держит цикл, а
     * {@code reconnectOnFailure()} крутил цикл на потоке вызывающего.
     *
     * <p>С #122 фабрики хранилищ делают одну попытку подключения, а не цикл, но долгой бывает и она: узел,
     * который принимает соединение и молчит, держит её до своего таймаута. Обещание закрытия — то же для любой
     * долгой фабрики, поэтому фабрики здесь по-прежнему долгие.
     */
    @Nested
    @DisplayName("Закрытие во время подключения (#114)")
    class CloseDuringConnect {

        private CapturedLog cmLog;

        @BeforeEach
        void captureLog() {
            cmLog = CapturedLog.of(ConnectionManager.class);
        }

        @AfterEach
        void releaseLog() {
            cmLog.close();
        }

        @Test
        @DisplayName("close обрывает идущий цикл: возвращается сразу, цикл остановлен, ожидающий получил closed")
        void closeCutsRunningConnectionLoop() throws Exception {
            var started = new CountDownLatch(1);
            var exited = new CountDownLatch(1);
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> interruptibleLoop(started, exited))
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();

            var waiting = cm.connectIfNeeded();
            assertTrue(started.await(5, TimeUnit.SECONDS));

            assertTimeoutPreemptively(Duration.ofSeconds(2), cm::close,
                    "close() не должен ждать конца цикла подключения");

            assertEquals(0, exited.getCount(), "к возврату close() цикл подключения уже остановлен");
            var ex = assertThrows(ExecutionException.class, () -> waiting.get(1, TimeUnit.SECONDS));
            assertEquals("closed", ex.getCause().getMessage());
            assertTrue(cmLog.events(Level.WARN).isEmpty(),
                    "цикл, откликнувшийся на прерывание, не повод для WARN");
        }

        @Test
        @DisplayName("close отдаёт ожидающему closed даже когда закрывающий поток вытеснен перед завершением result (#178)")
        void closeDeliversClosedEvenWhenSupplierIsDelayed() throws Exception {
            var started = new CountDownLatch(1);
            var exited = new CountDownLatch(1);
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> interruptibleLoop(started, exited))
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> {
                        try {
                            exited.await(200, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        return new IllegalStateException("closed");
                    })
                    .build();

            var waiting = cm.connectIfNeeded();
            assertTrue(started.await(5, TimeUnit.SECONDS));

            cm.close();

            assertEquals(0, exited.getCount(), "цикл подключения остановлен");
            var ex = assertThrows(ExecutionException.class, () -> waiting.get(1, TimeUnit.SECONDS));
            assertEquals("closed", ex.getCause().getMessage());
        }

        @Test
        @DisplayName("Цикл, глухой к прерыванию: ожидающие получают closed сразу, close ждёт не дольше предела, "
                + "поздний клиент закрыт ровно один раз")
        void closeBoundsWaitForLoopIgnoringInterrupt() throws Exception {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var closedClients = new AtomicInteger();
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> {
                        started.countDown();
                        awaitUninterruptibly(release); // клиентская библиотека, не замечающая прерывания
                        return TEST_CLIENT;
                    })
                    .closeAction(_ -> closedClients.incrementAndGet())
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();
            try {
                var waiting = cm.connectIfNeeded();
                assertTrue(started.await(5, TimeUnit.SECONDS));

                var closing = CompletableFuture.runAsync(cm::close);

                var ex = assertThrows(ExecutionException.class, () -> waiting.get(1, TimeUnit.SECONDS),
                        "ожидающий получает отказ сразу, а не после цикла");
                assertEquals("closed", ex.getCause().getMessage());
                assertFalse(closing.isDone(), "close() ещё ждёт цикл в пределах своего бюджета");

                closing.get(ConnectionManager.CONNECT_STOP_WAIT.toSeconds() + 3, TimeUnit.SECONDS);
                assertTrue(cmLog.events(Level.WARN).stream().anyMatch(
                                e -> e.getFormattedMessage().startsWith("[test] Connection attempt did not stop")),
                        "не остановившийся цикл называется в WARN с именем менеджера");

                release.countDown();
                await().atMost(5, TimeUnit.SECONDS).until(() -> closedClients.get() == 1);
                assertNull(cm.getClient(), "клиент, созданный после закрытия, не остаётся в менеджере");
                assertEquals(1, closedClients.get(), "клиент закрыт ровно один раз");
            } finally {
                release.countDown();
            }
        }

        @ParameterizedTest(name = "колбэк падает: {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("Закрытие посреди onConnected: close не ждёт колбэк, клиент закрыт ровно один раз, "
                + "ожидающий получил closed")
        void closeDuringOnConnectedClosesClientOnce(boolean callbackFails) throws Exception {
            var inCallback = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var callbackDone = new CountDownLatch(1);
            var closedClients = new AtomicInteger();
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> TEST_CLIENT)
                    .onConnected(_ -> {
                        inCallback.countDown();
                        awaitUninterruptibly(release);
                        callbackDone.countDown();
                        if (callbackFails) {
                            throw new IllegalStateException("health check failed");
                        }
                    })
                    .closeAction(_ -> closedClients.incrementAndGet())
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();
            try {
                var waiting = cm.connectIfNeeded();
                assertTrue(inCallback.await(5, TimeUnit.SECONDS));

                var closing = CompletableFuture.runAsync(cm::close);
                await().atMost(2, TimeUnit.SECONDS).until(() -> closedClients.get() == 1);

                // Колбэк заканчивается уже на закрытом клиенте. Упав, он не должен закрыть клиента вторым
                // откатом в applyConnectedClient; пройдя — ни вернуть клиента, ни закрыть его снова.
                release.countDown();
                assertTrue(callbackDone.await(5, TimeUnit.SECONDS));
                closing.get(ConnectionManager.CONNECT_STOP_WAIT.toSeconds() + 3, TimeUnit.SECONDS);
                var ex = assertThrows(ExecutionException.class, () -> waiting.get(1, TimeUnit.SECONDS));
                assertEquals("closed", ex.getCause().getMessage());
                assertEquals(1, closedClients.get(), "клиент закрыт ровно один раз");
                assertNull(cm.getClient());
            } finally {
                release.countDown();
            }
        }

        @Test
        @DisplayName("reconnectOnFailure крутит цикл не на потоке вызывающего; close не оставляет вызывающему флаг прерывания")
        void reconnectLoopRunsOffCallerThread() throws Exception {
            var calls = new AtomicInteger();
            var loopThread = new AtomicReference<Thread>();
            var started = new CountDownLatch(1);
            var exited = new CountDownLatch(1);
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> {
                        if (calls.incrementAndGet() == 1) {
                            return "client-1";
                        }
                        loopThread.set(Thread.currentThread());
                        return interruptibleLoop(started, exited);
                    })
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();
            cm.connectIfNeeded().get(5, TimeUnit.SECONDS);

            var caller = ReconnectCaller.start(cm);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertNotSame(caller.thread(), loopThread.get(), "цикл подключения идёт на потоке менеджера");

            assertTimeoutPreemptively(Duration.ofSeconds(2), cm::close);
            caller.thread().join(2_000);

            assertFalse(caller.thread().isAlive(), "закрытие освобождает ждущего вызывающего");
            assertNotNull(caller.failure().get(), "переподключение не состоялось — вызывающий узнаёт об этом");
            assertEquals("closed", caller.failure().get().getMessage());
            assertEquals(Boolean.FALSE, caller.interruptedAfter().get(),
                    "поток вызывающего не прерван: на нём ещё пойдёт запись батча в спилл");
            assertEquals(0, exited.getCount(), "цикл подключения остановлен");
        }

        @Test
        @DisplayName("Прерванный вызывающий reconnectOnFailure перестаёт ждать, цикл подключения продолжается")
        void interruptedCallerStopsWaitingWhileLoopGoesOn() throws Exception {
            var calls = new AtomicInteger();
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var loopInterrupted = new AtomicBoolean();
            var cm = ConnectionManager.<String>builder("test")
                    .connectFactory(() -> {
                        if (calls.incrementAndGet() == 1) {
                            return "client-1";
                        }
                        started.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException _) {
                            loopInterrupted.set(true);
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("connection interrupted");
                        }
                        return "client-2";
                    })
                    .closeAction(_ -> {})
                    .closedExceptionSupplier(() -> new IllegalStateException("closed"))
                    .build();
            try {
                cm.connectIfNeeded().get(5, TimeUnit.SECONDS);

                var caller = ReconnectCaller.start(cm);
                assertTrue(started.await(5, TimeUnit.SECONDS));

                caller.thread().interrupt();
                caller.thread().join(2_000);
                assertFalse(caller.thread().isAlive(), "прерванный вызывающий перестал ждать");
                assertEquals(Boolean.TRUE, caller.interruptedAfter().get(), "флаг прерывания вызывающего восстановлен");
                var failure = assertInstanceOf(IllegalStateException.class, caller.failure().get());
                assertInstanceOf(InterruptedException.class, failure.getCause(),
                        "отказ — прерванное ожидание, а не закрытие менеджера: " + failure);
                assertFalse(cm.isClosed());

                release.countDown();
                await().atMost(5, TimeUnit.SECONDS).until(() -> "client-2".equals(cm.getClient()));
                assertFalse(loopInterrupted.get(), "прерывание вызывающего не дошло до цикла подключения");
            } finally {
                release.countDown();
                cm.close();
            }
        }

        @Test
        @DisplayName("awaitClose: закрытие будит паузу вызывающего, не прерывая его поток")
        void closeWakesCallerPause() throws Exception {
            var cm = defaultBuilder().build();
            var closedDuringPause = new AtomicReference<Boolean>();
            var interruptedAfter = new AtomicReference<Boolean>();
            var caller = Thread.ofVirtual().start(() -> {
                try {
                    closedDuringPause.set(cm.awaitClose(Duration.ofSeconds(30)));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            });
            await().atMost(5, TimeUnit.SECONDS).until(() -> caller.getState() == Thread.State.TIMED_WAITING);

            cm.close();
            caller.join(2_000);

            assertFalse(caller.isAlive(), "пауза закончилась закрытием, а не через 30 с");
            assertEquals(Boolean.TRUE, closedDuringPause.get());
            assertEquals(Boolean.FALSE, interruptedAfter.get(), "поток вызывающего не прерван");
        }

        @Test
        @DisplayName("awaitClose: без закрытия выжидает паузу целиком, после закрытия возвращается сразу")
        void awaitCloseWaitsOutPauseUnlessClosed() throws Exception {
            var cm = defaultBuilder().build();

            long started = System.nanoTime();
            assertFalse(cm.awaitClose(Duration.ofMillis(200)));
            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofMillis(200)) >= 0,
                    "пауза выжидается целиком");

            cm.close();
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertTrue(cm.awaitClose(Duration.ofSeconds(30))));
        }

        @Test
        @DisplayName("awaitClose: закрытый менеджер отвечает true и прерванному вызывающему, флаг прерывания не снимает")
        void awaitCloseOnClosedManagerAnswersInterruptedCaller() throws Exception {
            var cm = defaultBuilder().build();
            cm.close();

            Thread.currentThread().interrupt();
            try {
                assertTrue(cm.awaitClose(Duration.ofSeconds(30)));
                assertTrue(Thread.currentThread().isInterrupted(), "флаг прерывания вызывающего не снят");
            } finally {
                Thread.interrupted();
            }
        }

        /** Поток, ждущий {@code reconnectOnFailure()}: его отказ и флаг прерывания после возврата. */
        private record ReconnectCaller(Thread thread, AtomicReference<RuntimeException> failure,
                                       AtomicReference<Boolean> interruptedAfter) {

            @SuppressWarnings("removal") // exercises deprecated-for-removal reconnectOnFailure cancellation
            static ReconnectCaller start(ConnectionManager<?> cm) {
                var failure = new AtomicReference<RuntimeException>();
                var interruptedAfter = new AtomicReference<Boolean>();
                var thread = Thread.ofVirtual().start(() -> {
                    try {
                        cm.reconnectOnFailure();
                    } catch (RuntimeException e) {
                        failure.set(e);
                    }
                    interruptedAfter.set(Thread.currentThread().isInterrupted());
                });
                return new ReconnectCaller(thread, failure, interruptedAfter);
            }
        }

        /**
         * Цикл подключения в духе хранилищ: попытки подключения с паузой, проверка прерывания между ними.
         * Сам до конца доходит только через 20 с — дольше любого ожидания в тестах.
         */
        private static String interruptibleLoop(CountDownLatch started, CountDownLatch exited) {
            started.countDown();
            try {
                long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                while (System.nanoTime() < deadline) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IllegalStateException("connection interrupted");
                    }
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }
                throw new IllegalStateException("Failed to connect");
            } finally {
                exited.countDown();
            }
        }

        private static void awaitUninterruptibly(CountDownLatch latch) {
            boolean interrupted = false;
            while (true) {
                try {
                    latch.await();
                    break;
                } catch (InterruptedException _) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Nested
    @DisplayName("Пауза асинхронной цепочки (#123)")
    class Pause {

        @Test
        @DisplayName("pause: без закрытия завершается успехом, выждав паузу целиком")
        void pauseCompletesOnceOver() throws Exception {
            var cm = defaultBuilder().build();

            long started = System.nanoTime();
            cm.pause(Duration.ofMillis(200)).get(5, TimeUnit.SECONDS);

            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofMillis(200)) >= 0,
                    "пауза выжидается целиком");
            cm.close();
        }

        @Test
        @DisplayName("pause: закрытие сразу обрывает паузу исключением закрытия")
        void closeFailsPauseAtOnce() {
            var cm = defaultBuilder().build();
            var pause = cm.pause(Duration.ofSeconds(30));

            cm.close();

            var ex = assertThrows(ExecutionException.class, () -> pause.get(1, TimeUnit.SECONDS),
                    "пауза кончилась закрытием, а не через 30 с");
            var closed = assertInstanceOf(IllegalStateException.class, ex.getCause());
            assertEquals("closed", closed.getMessage());
        }

        @Test
        @DisplayName("pause: на закрытом менеджере пауза сразу кончается исключением закрытия")
        void pauseOnClosedManagerFailsAtOnce() {
            var cm = defaultBuilder().build();
            cm.close();

            var pause = cm.pause(Duration.ofSeconds(30));

            assertTrue(pause.isCompletedExceptionally());
            var ex = assertThrows(ExecutionException.class, pause::get);
            assertEquals("closed", ex.getCause().getMessage());
        }

        @Test
        @DisplayName("pause: стадия, привязанная без исполнителя, идёт на собственном виртуальном потоке паузы")
        void stageAfterPauseRunsOnPauseThread() throws Exception {
            var cm = defaultBuilder().build();

            Thread stageThread = cm.pause(Duration.ofMillis(100))
                    .thenApply(_ -> Thread.currentThread())
                    .get(5, TimeUnit.SECONDS);

            assertTrue(stageThread.isVirtual());
            assertEquals("test-pause", stageThread.getName());
            cm.close();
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
        @SuppressWarnings("removal") // exercises deprecated-for-removal reconnectOnFailure callback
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
