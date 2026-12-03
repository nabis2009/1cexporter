package com.onec.log.exporter.circuitbreaker;

import com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.TestError;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.failCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link CircuitBreaker#executeAsync}: исход вызова записывается один раз, когда кончилась его стадия, а не когда
 * её начали (#125). До него сервисы запросов ES/OS брали разрешение через {@code isCallPermitted()} и записывали
 * исход руками: синхронное исключение клиента не записывало ничего, а неудачный разбор ответа — удачу и неудачу
 * сразу.
 */
@DisplayName("CircuitBreaker.executeAsync")
class CircuitBreakerExecuteAsyncTest {

    private static final Duration WAIT = Duration.ofMillis(50);

    @Test
    @DisplayName("Удача записывается, когда стадия кончилась, и до того, как результат увидит вызывающий")
    void successIsRecordedWhenStageCompletes() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait();
        var stage = new CompletableFuture<String>();

        CompletableFuture<String> result = breaker.executeAsync(() -> stage);
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState(), "проба ещё идёт");
        CompletableFuture<CircuitBreaker.State> seenByCaller = result.thenApply(_ -> breaker.getState());

        stage.complete("ok");

        assertEquals("ok", result.join());
        assertEquals(CircuitBreaker.State.CLOSED, seenByCaller.join());
    }

    @Test
    @DisplayName("Неудача стадии — учтённая неудача")
    void failedStageIsCountedFailure() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait();
        var stage = new CompletableFuture<String>();
        CompletableFuture<String> result = breaker.executeAsync(() -> stage);

        stage.completeExceptionally(new IllegalStateException("backend failure"));

        var thrown = assertThrows(CompletionException.class, result::join);
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
    }

    @Test
    @DisplayName("Исключение вместо стадии — неуспешный future и учтённая неудача, а не выброс")
    void operationThrowingInsteadOfStartingEndsTheTrial() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait();

        CompletableFuture<String> result = breaker.executeAsync(() -> {
            throw new IllegalStateException("could not start");
        });

        var thrown = assertThrows(CompletionException.class, result::join);
        assertInstanceOf(IllegalStateException.class, thrown.getCause());
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
    }

    @Test
    @DisplayName("Error вместо стадии — неуспешный future и учтённая неудача")
    void operationThrowingErrorEndsTheTrial() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait();

        CompletableFuture<String> result = breaker.executeAsync(() -> {
            throw new TestError();
        });

        var thrown = assertThrows(CompletionException.class, result::join);
        assertInstanceOf(TestError.class, thrown.getCause());
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
    }

    @Test
    @DisplayName("null вместо стадии — неуспешный future и учтённая неудача")
    void operationReturningNullEndsTheTrial() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait();

        CompletableFuture<String> result = breaker.executeAsync(() -> (CompletionStage<String>) null);

        var thrown = assertThrows(CompletionException.class, result::join);
        assertInstanceOf(NullPointerException.class, thrown.getCause());
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
    }

    @Test
    @DisplayName("Отвергнутый вызов не начинается: future неуспешен с CircuitBreakerOpenException")
    void rejectionFailsTheFutureWithoutStarting() {
        CircuitBreaker breaker = breaker();
        failCalls(breaker, 1);
        var started = new AtomicBoolean();

        CompletableFuture<String> result = breaker.executeAsync(() -> {
            started.set(true);
            return CompletableFuture.completedFuture("should not run");
        });

        var thrown = assertThrows(CompletionException.class, result::join);
        assertInstanceOf(CircuitBreakerOpenException.class, thrown.getCause());
        assertFalse(started.get());
    }

    private static CircuitBreaker breaker() {
        return CircuitBreaker.builder("test")
                .failureThreshold(1)
                .waitDurationInOpenState(WAIT)
                .permittedCallsInHalfOpen(1)
                .build();
    }

    private static CircuitBreaker openWithElapsedWait() throws InterruptedException {
        CircuitBreaker breaker = breaker();
        failCalls(breaker, 1);
        Thread.sleep(WAIT.multipliedBy(2)); // NOSONAR - testing time-based transition
        return breaker;
    }
}
