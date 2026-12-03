package com.onec.log.exporter.circuitbreaker;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.failCalls;
import static org.junit.jupiter.api.Assertions.*;

@DisplayName("CircuitBreaker")
class CircuitBreakerTest {

    @Nested
    @DisplayName("Начальное состояние")
    class InitialState {

        @Test
        @DisplayName("Должен начинаться в состоянии CLOSED")
        void shouldStartInClosedState() {
            CircuitBreaker cb = CircuitBreaker.builder("test").build();
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        }

        @Test
        @DisplayName("Должен возвращать сконфигурированное имя")
        void shouldReturnConfiguredName() {
            CircuitBreaker cb = CircuitBreaker.builder("my-service").build();
            assertEquals("my-service", cb.getName());
        }

        @Test
        @DisplayName("Счётчик ошибок должен быть равен нулю")
        void shouldHaveZeroFailureCount() {
            CircuitBreaker cb = CircuitBreaker.builder("test").build();
            assertEquals(0, cb.getFailureCount());
        }
    }

    @Nested
    @DisplayName("Состояние CLOSED")
    class ClosedState {

        @Test
        @DisplayName("Должен разрешать вызовы в состоянии CLOSED")
        void shouldAllowCallsInClosedState() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test").build();

            String result = cb.execute(() -> "success");

            assertEquals("success", result);
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        }

        @Test
        @DisplayName("Должен переходить в OPEN после достижения порога ошибок")
        void shouldTransitionToOpenAfterThresholdFailures() {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(3)
                    .build();

            for (int i = 0; i < 3; i++) {
                try {
                    cb.execute(() -> { throw new RuntimeException("fail"); });
                } catch (Exception _) {
                    // expected - testing failure threshold
                }
            }

            assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        }

        @Test
        @DisplayName("Счётчик ошибок должен сбрасываться после успешного вызова")
        void shouldResetFailureCountAfterSuccess() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(3)
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) {
                // expected - testing failure count increment
            }
            assertEquals(1, cb.getFailureCount());

            cb.execute(() -> "success");
            assertEquals(0, cb.getFailureCount());
        }
    }

    @Nested
    @DisplayName("Состояние OPEN")
    class OpenState {

        @Test
        @DisplayName("Должен отклонять вызовы в состоянии OPEN")
        void shouldRejectCallsInOpenState() {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofSeconds(60))
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) {
                // expected - triggering open state
            }

            assertEquals(CircuitBreaker.State.OPEN, cb.getState());

            assertThrows(CircuitBreakerOpenException.class, () ->
                cb.execute(() -> "should not run")
            );
        }

        @Test
        @DisplayName("Должен переходить в HALF_OPEN после истечения времени ожидания")
        void shouldTransitionToHalfOpenAfterWaitDuration() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofMillis(50))
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) {
                // expected - triggering open state
            }

            assertEquals(CircuitBreaker.State.OPEN, cb.getState());

            Thread.sleep(100); // NOSONAR - testing time-based transition

            assertEquals(CircuitBreaker.State.HALF_OPEN, cb.execute(cb::getState), "the call is the trial");
        }

        @Test
        @DisplayName("getProbeState: OPEN до истечения ожидания, HALF_OPEN после — без перехода и без траты пропуска")
        void probeStateReportsHalfOpenOnceWaitElapsedWithoutSideEffects() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofMillis(50))
                    .permittedCallsInHalfOpen(1)
                    .build();
            failCalls(cb, 1);

            assertEquals(CircuitBreaker.State.OPEN, cb.getProbeState(), "wait not elapsed yet");

            Thread.sleep(100); // NOSONAR - testing time-based transition

            assertEquals(CircuitBreaker.State.HALF_OPEN, cb.getProbeState());
            assertEquals(CircuitBreaker.State.OPEN, cb.getState(), "asking must not transition the breaker");
            // The single half-open permit is still there: asking did not take it.
            assertEquals("probe", cb.execute(() -> "probe"));
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        }

        /**
         * The storages report their breaker through {@link CircuitBreakerOwner}; the probe state, not
         * the raw one, is what keeps an idle exporter's buffer replayed (issue #112). That none of them
         * goes around it is checked by {@code StorageCircuitBreakerStateTest}.
         */
        @Test
        @DisplayName("CircuitBreakerOwner отдаёт пробное состояние, а не сырое")
        void ownerReportsProbeState() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofMillis(50))
                    .build();
            CircuitBreakerOwner owner = () -> cb;
            failCalls(cb, 1);

            Thread.sleep(100); // NOSONAR - testing time-based transition

            assertEquals(CircuitBreaker.State.OPEN, cb.getState(), "precondition: still OPEN until a call");
            assertEquals(CircuitBreaker.State.HALF_OPEN, owner.getCircuitBreakerState());
        }
    }

    @Nested
    @DisplayName("Состояние HALF_OPEN")
    class HalfOpenState {

        @Test
        @DisplayName("Должен переходить в CLOSED после успешных вызовов в HALF_OPEN")
        void shouldTransitionToClosedAfterSuccessfulCallsInHalfOpen() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofMillis(10))
                    .permittedCallsInHalfOpen(2)
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) {
                // expected - triggering open state
            }

            Thread.sleep(50); // NOSONAR - testing time-based transition

            cb.execute(() -> "success1");
            cb.execute(() -> "success2");

            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        }

        @Test
        @DisplayName("Должен возвращаться в OPEN при ошибке в HALF_OPEN")
        void shouldReturnToOpenOnFailureInHalfOpen() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofMillis(10))
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) {
                // expected - triggering open state
            }

            Thread.sleep(50); // NOSONAR - testing time-based transition

            try {
                cb.execute(() -> { throw new RuntimeException("fail again"); });
            } catch (Exception _) {
                // expected - testing failure in half-open state
            }

            assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        }

        @Test
        @DisplayName("Должен ограничивать количество вызовов в HALF_OPEN")
        void shouldLimitCallsInHalfOpen() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofMillis(10))
                    .permittedCallsInHalfOpen(2)
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) {
                // expected - triggering open state
            }

            Thread.sleep(50); // NOSONAR - testing time-based transition

            HeldCall first = HeldCall.start(cb);  // 1st trial (also transitions OPEN → HALF_OPEN)
            HeldCall second = HeldCall.start(cb); // 2nd trial
            assertThrows(CircuitBreakerOpenException.class, () -> cb.execute(() -> "third")); // limit reached

            first.succeed();
            second.succeed();
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        }
    }

    @Nested
    @DisplayName("Сброс состояния")
    class Reset {

        @Test
        @DisplayName("reset должен возвращать в состояние CLOSED")
        void shouldResetToClosedState() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) {
                // expected - triggering open state
            }

            assertEquals(CircuitBreaker.State.OPEN, cb.getState());

            cb.reset();

            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
            assertEquals(0, cb.getFailureCount());
        }
    }

    /**
     * Ручной API публичен до 3.0 (#125). Исход, записанный руками, не привязан ни к какому вызову и идёт в счёт
     * того состояния, которое circuit breaker видит сейчас: в HALF_OPEN — текущего эпизода.
     */
    @Nested
    @DisplayName("Ручной API (deprecated до 3.0)")
    @SuppressWarnings("removal")
    class DeprecatedManualApi {

        @Test
        @DisplayName("isCallPermitted: true в CLOSED, false в OPEN")
        void isCallPermittedFollowsState() {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofSeconds(60))
                    .build();
            assertTrue(cb.isCallPermitted());

            cb.recordFailure();

            assertEquals(CircuitBreaker.State.OPEN, cb.getState());
            assertFalse(cb.isCallPermitted());
        }

        @Test
        @DisplayName("В CLOSED recordFailure идёт в порог, recordSuccess сбрасывает счётчик неудач")
        void recordedOutcomesInClosed() {
            CircuitBreaker cb = CircuitBreaker.builder("test").failureThreshold(3).build();

            cb.recordFailure();
            cb.recordFailure();
            assertEquals(2, cb.getFailureCount());

            cb.recordSuccess();
            assertEquals(0, cb.getFailureCount());
        }

        @Test
        @DisplayName("В HALF_OPEN ручные удачи идут в счёт текущего эпизода и закрывают circuit breaker")
        void recordedSuccessesCloseHalfOpen() throws Exception {
            CircuitBreaker cb = openWithElapsedWait();

            assertTrue(cb.isCallPermitted()); // also transitions OPEN → HALF_OPEN
            assertTrue(cb.isCallPermitted());
            assertFalse(cb.isCallPermitted(), "both trial calls are taken");

            cb.recordSuccess();
            assertEquals(CircuitBreaker.State.HALF_OPEN, cb.getState());
            cb.recordSuccess();
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        }

        @Test
        @DisplayName("В HALF_OPEN ручная неудача снова размыкает circuit breaker")
        void recordedFailureReopensHalfOpen() throws Exception {
            CircuitBreaker cb = openWithElapsedWait();
            assertTrue(cb.isCallPermitted());

            cb.recordFailure();

            assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        }

        /** Разомкнут, ожидание истекло, проб — две. */
        private static CircuitBreaker openWithElapsedWait() throws InterruptedException {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofMillis(50))
                    .permittedCallsInHalfOpen(2)
                    .build();
            failCalls(cb, 1);
            Thread.sleep(100); // NOSONAR - testing time-based transition
            return cb;
        }
    }

    @Nested
    @DisplayName("Потокобезопасность")
    class ThreadSafety {

        @Test
        @DisplayName("Concurrent success и failure в HALF_OPEN не должны вызывать некорректный переход")
        void shouldHandleConcurrentSuccessAndFailureInHalfOpen() throws Exception {
            for (int iteration = 0; iteration < 100; iteration++) {
                CircuitBreaker cb = CircuitBreaker.builder("race-test-" + iteration)
                        .failureThreshold(1)
                        .waitDurationInOpenState(Duration.ofMillis(1))
                        .permittedCallsInHalfOpen(2)
                        .build();

                failCalls(cb, 1);
                assertEquals(CircuitBreaker.State.OPEN, cb.getState());

                Thread.sleep(5); // NOSONAR - testing time-based transition

                HeldCall success = HeldCall.start(cb);
                HeldCall failure = HeldCall.start(cb);
                assertEquals(CircuitBreaker.State.HALF_OPEN, cb.getState());

                endTogether(success::succeed, failure::fail);

                CircuitBreaker.State finalState = cb.getState();
                assertTrue(finalState == CircuitBreaker.State.OPEN || finalState == CircuitBreaker.State.CLOSED,
                        "Final state should be OPEN or CLOSED, not HALF_OPEN");
            }
        }

        @Test
        @DisplayName("onSuccess не должен сбрасывать failureCount если CB уже перешёл в OPEN")
        void onSuccessShouldNotResetFailureCountAfterTransitionToOpen() throws Exception {
            for (int iteration = 0; iteration < 200; iteration++) {
                CircuitBreaker cb = CircuitBreaker.builder("race-reset-" + iteration)
                        .failureThreshold(2)
                        .waitDurationInOpenState(Duration.ofSeconds(60))
                        .build();

                failCalls(cb, 1);
                assertEquals(1, cb.getFailureCount());
                assertEquals(CircuitBreaker.State.CLOSED, cb.getState());

                HeldCall success = HeldCall.start(cb);
                HeldCall failure = HeldCall.start(cb);

                endTogether(success::succeed, failure::fail);

                CircuitBreaker.State finalState = cb.getState();
                if (finalState == CircuitBreaker.State.OPEN) {
                    assertEquals(0, cb.getFailureCount(),
                            "failureCount must be 0 when CB is OPEN (reset by transitionToOpen)");
                } else {
                    assertTrue(cb.getFailureCount() <= 1,
                            "failureCount must be 0 or 1 when CB stayed CLOSED: "
                            + "0 if success reset before failure, 1 if failure recorded after success reset");
                }
            }
        }

        @Test
        @DisplayName("Должен быть потокобезопасным при конкурентных вызовах")
        void shouldBeThreadSafe() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test")
                    .failureThreshold(100)
                    .build();

            int threads = 10;
            int callsPerThread = 50;
            AtomicInteger successCount = new AtomicInteger(0);

            try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
                CountDownLatch latch = new CountDownLatch(threads);

                for (int t = 0; t < threads; t++) {
                    executor.submit(() -> {
                        try {
                            for (int i = 0; i < callsPerThread; i++) {
                                try {
                                    cb.execute(() -> {
                                        successCount.incrementAndGet();
                                        return null;
                                    });
                                } catch (Exception _) {
                                    // not expected in this test - all calls should succeed
                                }
                            }
                        } finally {
                            latch.countDown();
                        }
                    });
                }

                assertTrue(latch.await(10, TimeUnit.SECONDS), "Test threads did not complete in time");
            }

            assertEquals(threads * callsPerThread, successCount.get());
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        }

        @Test
        @DisplayName("Размыкание из CLOSED не позволяет параллельному вызову пропустить ожидание OPEN (#127)")
        void openingFromClosedNeverSkipsOpenWait() throws Exception {
            for (int iteration = 0; iteration < 500; iteration++) {
                AtomicInteger halfOpenTransitions = new AtomicInteger(0);
                CircuitBreaker cb = CircuitBreaker.builder("open-wait-race-" + iteration)
                        .failureThreshold(1)
                        .waitDurationInOpenState(Duration.ofSeconds(60))
                        .build();
                cb.setMetricsListener(new CircuitBreaker.MetricsListener() {
                    @Override
                    public void onCall(CircuitBreaker.CallOutcome outcome) {
                        // not asserted
                    }

                    @Override
                    public void onTransition(CircuitBreaker.State from, CircuitBreaker.State to) {
                        if (to == CircuitBreaker.State.HALF_OPEN) {
                            halfOpenTransitions.incrementAndGet();
                        }
                    }
                });

                CountDownLatch start = new CountDownLatch(1);
                AtomicInteger probeSawHalfOpen = new AtomicInteger(0);
                Thread tripper = Thread.ofVirtual().start(() -> {
                    try {
                        start.await();
                        failCalls(cb, 1);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });
                Thread caller = Thread.ofVirtual().start(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 20; i++) {
                            if (cb.getProbeState() == CircuitBreaker.State.HALF_OPEN) {
                                probeSawHalfOpen.incrementAndGet();
                            }
                            try {
                                cb.execute(() -> {
                                    throw new IllegalStateException("neutral");
                                }, _ -> false);
                            } catch (CircuitBreakerOpenException _) {
                                // expected while OPEN
                            } catch (Exception _) {
                                // neutral outcome in CLOSED — does not reset failureCount
                            }
                        }
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });

                start.countDown();
                assertTrue(tripper.join(Duration.ofSeconds(5)));
                assertTrue(caller.join(Duration.ofSeconds(5)));

                assertEquals(0, halfOpenTransitions.get(),
                        "waitDurationInOpenState=60s must never transition to HALF_OPEN immediately");
                assertEquals(0, probeSawHalfOpen.get(),
                        "getProbeState() must never observe OPEN before openedAt is stamped");
                assertEquals(CircuitBreaker.State.OPEN, cb.getState());
            }
        }
    }

    /** Ends two held calls from two threads at once, so that their outcomes race. */
    private static void endTogether(HeldCallEnd first, HeldCallEnd second) throws Exception {
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Exception> errors = new CopyOnWriteArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (HeldCallEnd end : List.of(first, second)) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    startLatch.await();
                    end.run();
                } catch (Exception e) {
                    errors.add(e);
                }
            }));
        }
        startLatch.countDown();
        for (Thread thread : threads) {
            assertTrue(thread.join(Duration.ofSeconds(5)));
        }
        assertTrue(errors.isEmpty(), errors::toString);
    }

    @FunctionalInterface
    private interface HeldCallEnd {
        void run() throws Exception;
    }

    @Nested
    @DisplayName("Выполнение Runnable")
    class RunnableExecution {

        @Test
        @DisplayName("Должен выполнять Runnable")
        void shouldExecuteRunnable() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test").build();
            AtomicInteger counter = new AtomicInteger(0);

            Runnable action = counter::incrementAndGet;
            cb.execute(action);

            assertEquals(1, counter.get());
        }
    }

    @Nested
    @DisplayName("Валидация null")
    class NullValidation {

        @Test
        @DisplayName("execute должен отклонять null Callable")
        void shouldRejectNullCallable() {
            CircuitBreaker cb = CircuitBreaker.builder("test").build();
            assertThrows(NullPointerException.class, () -> cb.execute((Callable<?>) null));
        }

        @Test
        @DisplayName("execute должен отклонять null Runnable")
        void shouldRejectNullRunnable() {
            CircuitBreaker cb = CircuitBreaker.builder("test").build();
            assertThrows(NullPointerException.class, () -> cb.execute((Runnable) null));
        }
    }

    @Nested
    @DisplayName("Валидация Builder")
    class BuilderValidation {

        @Test
        @DisplayName("builder должен отклонять null имя")
        void shouldRejectNullName() {
            assertThrows(NullPointerException.class, () ->
                CircuitBreaker.builder(null)
            );
        }

        @Test
        @DisplayName("failureThreshold должен отклонять ноль")
        void shouldRejectZeroFailureThreshold() {
            var builder = CircuitBreaker.builder("test");
            assertThrows(IllegalArgumentException.class, () -> builder.failureThreshold(0));
        }

        @Test
        @DisplayName("failureThreshold должен отклонять отрицательные значения")
        void shouldRejectNegativeFailureThreshold() {
            var builder = CircuitBreaker.builder("test");
            assertThrows(IllegalArgumentException.class, () -> builder.failureThreshold(-1));
        }

        @Test
        @DisplayName("waitDurationInOpenState должен отклонять Duration.ZERO")
        void shouldRejectZeroWaitDuration() {
            var builder = CircuitBreaker.builder("test");
            assertThrows(IllegalArgumentException.class, () -> builder.waitDurationInOpenState(Duration.ZERO));
        }

        @Test
        @DisplayName("waitDurationInOpenState должен отклонять отрицательную Duration")
        void shouldRejectNegativeWaitDuration() {
            var builder = CircuitBreaker.builder("test");
            var negativeDuration = Duration.ofMillis(-100);
            assertThrows(IllegalArgumentException.class, () -> builder.waitDurationInOpenState(negativeDuration));
        }

        @Test
        @DisplayName("waitDurationInOpenState должен отклонять null")
        void shouldRejectNullWaitDuration() {
            var builder = CircuitBreaker.builder("test");
            assertThrows(NullPointerException.class, () -> builder.waitDurationInOpenState(null));
        }

        @Test
        @DisplayName("permittedCallsInHalfOpen должен отклонять ноль")
        void shouldRejectZeroPermittedCalls() {
            var builder = CircuitBreaker.builder("test");
            assertThrows(IllegalArgumentException.class, () -> builder.permittedCallsInHalfOpen(0));
        }

        @Test
        @DisplayName("permittedCallsInHalfOpen должен отклонять отрицательные значения")
        void shouldRejectNegativePermittedCalls() {
            var builder = CircuitBreaker.builder("test");
            assertThrows(IllegalArgumentException.class, () -> builder.permittedCallsInHalfOpen(-1));
        }
    }

    @Nested
    @DisplayName("CircuitBreakerOpenException")
    class ExceptionDetails {

        @Test
        @DisplayName("Исключение должно содержать детали")
        void circuitBreakerOpenExceptionShouldContainDetails() {
            CircuitBreaker cb = CircuitBreaker.builder("test-cb")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofSeconds(30))
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) {
                // expected - triggering open state
            }

            try {
                cb.execute(() -> "should fail");
                fail("Expected CircuitBreakerOpenException");
            } catch (CircuitBreakerOpenException e) {
                assertEquals("test-cb", e.getCircuitBreakerName());
                assertNotNull(e.getRemainingWaitDuration());
                assertTrue(e.getMessage().contains("test-cb"));
            } catch (Exception e) {
                fail("Unexpected exception: " + e);
            }
        }
    }

    @Nested
    @DisplayName("Интеграция с Micrometer")
    class MicrometerIntegration {

        private MeterRegistry registry;

        @BeforeEach
        void setUp() {
            registry = new SimpleMeterRegistry();
        }

        @Test
        @DisplayName("CB без MeterRegistry не регистрирует метрики")
        void shouldNotRegisterMetricsWithoutMeterRegistry() {
            CircuitBreaker.builder("no-metrics")
                    .build();

            assertTrue(registry.getMeters().isEmpty());
        }

        @Test
        @DisplayName("Gauge state начальное значение = 0 (CLOSED)")
        void shouldReportInitialStateAsClosed() {
            CircuitBreaker cb = CircuitBreaker.builder("test-gauge")
                    .meterRegistry(registry)
                    .build();

            Gauge stateGauge = registry.get("onec.log.circuit.breaker.state")
                    .tag("name", "test-gauge")
                    .gauge();

            assertNotNull(stateGauge);
            assertEquals(0.0, stateGauge.value());
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
        }

        @Test
        @DisplayName("После 5 failures: state=OPEN, failures=5, calls[failure]=5, transition CLOSED->OPEN")
        void shouldTrackFailuresAndTransitionToOpen() {
            CircuitBreaker cb = CircuitBreaker.builder("test-failures")
                    .failureThreshold(5)
                    .waitDurationInOpenState(Duration.ofSeconds(60))
                    .meterRegistry(registry)
                    .build();

            for (int i = 0; i < 5; i++) {
                try {
                    cb.execute(() -> { throw new RuntimeException("fail"); });
                } catch (Exception _) { // expected - testing failure count with metrics
                }
            }

            assertEquals(CircuitBreaker.State.OPEN, cb.getState());

            Gauge stateGauge = registry.get("onec.log.circuit.breaker.state")
                    .tag("name", "test-failures")
                    .gauge();
            assertEquals(1.0, stateGauge.value());

            Counter failuresCounter = registry.get("onec.log.circuit.breaker.failures")
                    .tag("name", "test-failures")
                    .counter();
            assertEquals(5.0, failuresCounter.count());

            Counter callsFailure = registry.get("onec.log.circuit.breaker.calls")
                    .tag("name", "test-failures")
                    .tag("outcome", "failure")
                    .counter();
            assertEquals(5.0, callsFailure.count());

            Counter transitionCounter = registry.get("onec.log.circuit.breaker.state.transitions")
                    .tag("name", "test-failures")
                    .tag("from", "CLOSED")
                    .tag("to", "OPEN")
                    .counter();
            assertEquals(1.0, transitionCounter.count());
        }

        @Test
        @DisplayName("Переход HALF_OPEN -> CLOSED после успешных вызовов")
        void shouldTrackHalfOpenToClosedTransition() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test-half-open")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofMillis(10))
                    .permittedCallsInHalfOpen(2)
                    .meterRegistry(registry)
                    .build();

            try {
                cb.execute(() -> { throw new RuntimeException("fail"); });
            } catch (Exception _) { // expected - trigger OPEN state
            }
            assertEquals(CircuitBreaker.State.OPEN, cb.getState());

            Thread.sleep(50); // NOSONAR - testing time-based transition

            cb.execute(() -> "success1");
            cb.execute(() -> "success2");

            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());

            Gauge stateGauge = registry.get("onec.log.circuit.breaker.state")
                    .tag("name", "test-half-open")
                    .gauge();
            assertEquals(0.0, stateGauge.value());

            Counter closedToOpen = registry.get("onec.log.circuit.breaker.state.transitions")
                    .tag("name", "test-half-open")
                    .tag("from", "CLOSED")
                    .tag("to", "OPEN")
                    .counter();
            assertEquals(1.0, closedToOpen.count());

            Counter openToHalfOpen = registry.get("onec.log.circuit.breaker.state.transitions")
                    .tag("name", "test-half-open")
                    .tag("from", "OPEN")
                    .tag("to", "HALF_OPEN")
                    .counter();
            assertEquals(1.0, openToHalfOpen.count());

            Counter halfOpenToClosed = registry.get("onec.log.circuit.breaker.state.transitions")
                    .tag("name", "test-half-open")
                    .tag("from", "HALF_OPEN")
                    .tag("to", "CLOSED")
                    .counter();
            assertEquals(1.0, halfOpenToClosed.count());

            Counter callsSuccess = registry.get("onec.log.circuit.breaker.calls")
                    .tag("name", "test-half-open")
                    .tag("outcome", "success")
                    .counter();
            assertEquals(2.0, callsSuccess.count());
        }

        @Test
        @DisplayName("Rejected calls инкрементируются при открытом CB")
        void shouldTrackRejectedCalls() {
            CircuitBreaker cb = CircuitBreaker.builder("test-rejected")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofSeconds(60))
                    .meterRegistry(registry)
                    .build();

            failCalls(cb, 1);
            assertEquals(CircuitBreaker.State.OPEN, cb.getState());

            for (int i = 0; i < 3; i++) {
                assertThrows(CircuitBreakerOpenException.class, () -> cb.execute(() -> "rejected"));
            }

            Counter rejectedCounter = registry.get("onec.log.circuit.breaker.calls")
                    .tag("name", "test-rejected")
                    .tag("outcome", "rejected")
                    .counter();
            assertEquals(3.0, rejectedCounter.count());
        }

        @Test
        @DisplayName("Rejected calls через execute() при открытом CB")
        void shouldTrackRejectedCallsViaExecute() {
            CircuitBreaker cb = CircuitBreaker.builder("test-rejected-exec")
                    .failureThreshold(1)
                    .waitDurationInOpenState(Duration.ofSeconds(60))
                    .meterRegistry(registry)
                    .build();

            failCalls(cb, 1);

            try {
                cb.execute(() -> "should not run");
            } catch (Exception _) { // expected - CB is OPEN, should reject
            }

            Counter rejectedCounter = registry.get("onec.log.circuit.breaker.calls")
                    .tag("name", "test-rejected-exec")
                    .tag("outcome", "rejected")
                    .counter();
            assertEquals(1.0, rejectedCounter.count());
        }

        @Test
        @DisplayName("Два CB с разными именами имеют независимые метрики")
        void shouldHaveIndependentMetricsForDifferentCircuitBreakers() {
            CircuitBreaker cb1 = CircuitBreaker.builder("cb-alpha")
                    .failureThreshold(3)
                    .meterRegistry(registry)
                    .build();

            CircuitBreaker cb2 = CircuitBreaker.builder("cb-beta")
                    .failureThreshold(3)
                    .meterRegistry(registry)
                    .build();

            failCalls(cb1, 3);

            failCalls(cb2, 1);

            Counter failures1 = registry.get("onec.log.circuit.breaker.failures")
                    .tag("name", "cb-alpha")
                    .counter();
            assertEquals(3.0, failures1.count());

            Counter failures2 = registry.get("onec.log.circuit.breaker.failures")
                    .tag("name", "cb-beta")
                    .counter();
            assertEquals(1.0, failures2.count());

            Gauge state1 = registry.get("onec.log.circuit.breaker.state")
                    .tag("name", "cb-alpha")
                    .gauge();
            assertEquals(1.0, state1.value());

            Gauge state2 = registry.get("onec.log.circuit.breaker.state")
                    .tag("name", "cb-beta")
                    .gauge();
            assertEquals(0.0, state2.value());
        }

        @Test
        @DisplayName("Успешные вызовы отслеживаются в calls[success]")
        void shouldTrackSuccessfulCalls() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test-success")
                    .meterRegistry(registry)
                    .build();

            cb.execute(() -> "result1");
            cb.execute(() -> "result2");
            cb.execute(() -> "result3");

            Counter callsSuccess = registry.get("onec.log.circuit.breaker.calls")
                    .tag("name", "test-success")
                    .tag("outcome", "success")
                    .counter();
            assertEquals(3.0, callsSuccess.count());

            Counter failuresCounter = registry.get("onec.log.circuit.breaker.failures")
                    .tag("name", "test-success")
                    .counter();
            assertEquals(0.0, failuresCounter.count());
        }

        @Test
        @DisplayName("Удачи и неудачи execute обновляют метрики")
        void shouldTrackMixedOutcomes() throws Exception {
            CircuitBreaker cb = CircuitBreaker.builder("test-manual")
                    .failureThreshold(5)
                    .meterRegistry(registry)
                    .build();

            cb.execute(() -> "result1");
            cb.execute(() -> "result2");
            failCalls(cb, 1);
            cb.execute(() -> "result3");

            Counter callsSuccess = registry.get("onec.log.circuit.breaker.calls")
                    .tag("name", "test-manual")
                    .tag("outcome", "success")
                    .counter();
            assertEquals(3.0, callsSuccess.count());

            Counter callsFailure = registry.get("onec.log.circuit.breaker.calls")
                    .tag("name", "test-manual")
                    .tag("outcome", "failure")
                    .counter();
            assertEquals(1.0, callsFailure.count());

            Counter failuresCounter = registry.get("onec.log.circuit.breaker.failures")
                    .tag("name", "test-manual")
                    .counter();
            assertEquals(1.0, failuresCounter.count());
        }

        @Test
        @DisplayName("reset() не инкрементирует transition counter")
        void resetShouldNotIncrementTransitionCounters() {
            CircuitBreaker cb = CircuitBreaker.builder("test-reset")
                    .failureThreshold(1)
                    .meterRegistry(registry)
                    .build();

            failCalls(cb, 1); // CLOSED -> OPEN
            assertEquals(CircuitBreaker.State.OPEN, cb.getState());

            cb.reset(); // administrative reset, no transition metric
            assertEquals(CircuitBreaker.State.CLOSED, cb.getState());

            Counter closedToOpen = registry.get("onec.log.circuit.breaker.state.transitions")
                    .tag("name", "test-reset")
                    .tag("from", "CLOSED")
                    .tag("to", "OPEN")
                    .counter();
            assertEquals(1.0, closedToOpen.count());

            // No HALF_OPEN->CLOSED transition should have been recorded
            Counter halfOpenToClosed = registry.get("onec.log.circuit.breaker.state.transitions")
                    .tag("name", "test-reset")
                    .tag("from", "HALF_OPEN")
                    .tag("to", "CLOSED")
                    .counter();
            assertEquals(0.0, halfOpenToClosed.count());

            Gauge stateGauge = registry.get("onec.log.circuit.breaker.state")
                    .tag("name", "test-reset")
                    .gauge();
            assertEquals(0.0, stateGauge.value());
        }
    }
}
