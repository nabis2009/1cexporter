package com.onec.log.exporter.circuitbreaker;

import java.util.concurrent.Callable;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Обвязка тестов circuit breaker. Исходы задаются вызовами через {@link CircuitBreaker#execute(Callable, Predicate)},
 * а не ручной записью: ручной исход не привязан ни к какому вызову (#125).
 */
public final class CircuitBreakerTestSupport {

    /** Сколько неудач подряд {@link #tripOpen} пробует, прежде чем признать, что circuit breaker не размыкается. */
    private static final int MAX_FAILURES_TO_OPEN = 100;

    private CircuitBreakerTestSupport() {
    }

    /** Неудача, которую {@link #countsAsFailure} не учитывает: нейтральный исход, как 4xx у HTTP-хранилищ. */
    public static final class NeutralFailure extends RuntimeException {
        public NeutralFailure() {
            super("request rejected by the storage");
        }
    }

    /** {@link Error} изнутри вызова — так в нём оказываются OutOfMemoryError, StackOverflowError и подобные. */
    public static final class TestError extends Error {
        public TestError() {
            super("error inside the call");
        }
    }

    /** Предикат вызовов в тестах: учитывается всё, кроме {@link NeutralFailure}. */
    public static boolean countsAsFailure(Throwable thrown) {
        return !(thrown instanceof NeutralFailure);
    }

    /** {@code times} учтённых неудач подряд; каждый из этих вызовов circuit breaker обязан пропустить. */
    public static void failCalls(CircuitBreaker breaker, int times) {
        for (int i = 0; i < times; i++) {
            assertThrows(IllegalStateException.class,
                    () -> breaker.execute(() -> {
                        throw new IllegalStateException("backend failure");
                    }));
        }
    }

    /** Вызов, который circuit breaker обязан пропустить, с нейтральным исходом. */
    public static void failNeutral(CircuitBreaker breaker) {
        assertThrows(NeutralFailure.class,
                () -> breaker.execute(() -> {
                    throw new NeutralFailure();
                }, CircuitBreakerTestSupport::countsAsFailure));
    }

    /** Учтённые неудачи, пока circuit breaker не разомкнётся. */
    public static void tripOpen(CircuitBreaker breaker) {
        for (int i = 0; i < MAX_FAILURES_TO_OPEN && breaker.getState() != CircuitBreaker.State.OPEN; i++) {
            failCalls(breaker, 1);
        }
        if (breaker.getState() != CircuitBreaker.State.OPEN) {
            throw new IllegalStateException("circuit breaker did not open after " + MAX_FAILURES_TO_OPEN + " failures");
        }
    }
}
