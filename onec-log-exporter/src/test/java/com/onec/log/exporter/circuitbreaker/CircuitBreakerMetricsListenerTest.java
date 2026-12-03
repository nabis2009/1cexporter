package com.onec.log.exporter.circuitbreaker;

import com.onec.log.exporter.circuitbreaker.CircuitBreaker.CallOutcome;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker.State;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;

import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.failCalls;
import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.failNeutral;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Слушатель метрик circuit breaker (#115): через него сессия экспортёра ведёт метры circuit breaker своего
 * хранилища под метками экспортёра.
 */
@DisplayName("CircuitBreaker — слушатель метрик (#115)")
class CircuitBreakerMetricsListenerTest {

    private final RecordingListener listener = new RecordingListener();

    @Test
    @DisplayName("слушатель получает удачу, учтённую неудачу и отвергнутый вызов, но не нейтральный исход")
    void reportsCountedOutcomesOnly() throws Exception {
        CircuitBreaker breaker = breaker(2);
        breaker.setMetricsListener(listener);

        breaker.execute(() -> "ok");
        failNeutral(breaker);
        failCalls(breaker, 2);
        assertThrows(CircuitBreakerOpenException.class, () -> breaker.execute(() -> "rejected"));

        assertEquals(List.of(CallOutcome.SUCCESS, CallOutcome.FAILURE, CallOutcome.FAILURE, CallOutcome.REJECTED),
                listener.calls);
    }

    @Test
    @DisplayName("асинхронный вызов сообщает исход, когда завершился, отвергнутый — сразу")
    void reportsAsyncOutcomes() {
        CircuitBreaker breaker = breaker(1);
        breaker.setMetricsListener(listener);

        breaker.executeAsync(() -> CompletableFuture.completedFuture("ok")).join();
        CompletableFuture<Object> failed = breaker.executeAsync(
                () -> CompletableFuture.failedFuture(new IllegalStateException("down")));
        assertThrows(ExecutionException.class, failed::get);
        assertThrows(ExecutionException.class, breaker.executeAsync(() -> CompletableFuture.completedFuture("x"))::get);

        assertEquals(List.of(CallOutcome.SUCCESS, CallOutcome.FAILURE, CallOutcome.REJECTED), listener.calls);
    }

    @Test
    @DisplayName("слушатель получает все переходы: CLOSED→OPEN→HALF_OPEN→OPEN→HALF_OPEN→CLOSED")
    void reportsEveryTransition() throws Exception {
        CircuitBreaker breaker = CircuitBreaker.builder("listener-transitions")
                .failureThreshold(1)
                .waitDurationInOpenState(Duration.ofMillis(50))
                .permittedCallsInHalfOpen(1)
                .build();
        breaker.setMetricsListener(listener);

        failCalls(breaker, 1);
        Thread.sleep(80); // NOSONAR - waiting out the OPEN state
        failCalls(breaker, 1);
        Thread.sleep(80); // NOSONAR - waiting out the OPEN state
        breaker.execute(() -> "ok");

        assertEquals(List.of(
                List.of(State.CLOSED, State.OPEN),
                List.of(State.OPEN, State.HALF_OPEN),
                List.of(State.HALF_OPEN, State.OPEN),
                List.of(State.OPEN, State.HALF_OPEN),
                List.of(State.HALF_OPEN, State.CLOSED)), listener.transitions);
    }

    @Test
    @DisplayName("снятый слушатель больше ничего не получает")
    void removedListenerHearsNothing() throws Exception {
        CircuitBreaker breaker = breaker(5);
        breaker.setMetricsListener(listener);
        breaker.execute(() -> "ok");

        breaker.setMetricsListener(null);
        breaker.execute(() -> "ok");

        assertEquals(List.of(CallOutcome.SUCCESS), listener.calls);
    }

    @Test
    @DisplayName("собственные метры circuit breaker считают вызовы и при установленном слушателе")
    void ownMetersCountAlongsideTheListener() throws Exception {
        var registry = new SimpleMeterRegistry();
        CircuitBreaker breaker = CircuitBreaker.builder("own-and-listener")
                .meterRegistry(registry)
                .build();
        breaker.setMetricsListener(listener);

        breaker.execute(() -> "ok");

        assertEquals(1.0, registry.get("onec.log.circuit.breaker.calls")
                .tag("name", "own-and-listener").tag("outcome", "success").counter().count());
        assertEquals(List.of(CallOutcome.SUCCESS), listener.calls);
    }

    private static CircuitBreaker breaker(int failureThreshold) {
        return CircuitBreaker.builder("listener-test")
                .failureThreshold(failureThreshold)
                .waitDurationInOpenState(Duration.ofSeconds(60))
                .build();
    }

    private static final class RecordingListener implements CircuitBreaker.MetricsListener {
        final List<CallOutcome> calls = new CopyOnWriteArrayList<>();
        final List<List<State>> transitions = new CopyOnWriteArrayList<>();

        @Override
        public void onCall(CallOutcome outcome) {
            calls.add(outcome);
        }

        @Override
        public void onTransition(State from, State to) {
            transitions.add(List.of(from, to));
        }
    }
}
