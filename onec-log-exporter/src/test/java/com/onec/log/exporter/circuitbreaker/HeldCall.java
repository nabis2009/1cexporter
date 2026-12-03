package com.onec.log.exporter.circuitbreaker;

import com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.NeutralFailure;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Вызов, который circuit breaker пропустил и который держится внутри {@code execute}, пока тест не выберет, чем он
 * кончится. Нужен там, где важно, в каком состоянии вызов пропущен и в каком кончился: две пробы разом, поздний
 * исход вызова, пропущенного до размыкания.
 */
final class HeldCall {

    private enum Outcome { SUCCESS, FAILURE, NEUTRAL }

    private final CompletableFuture<Void> admitted = new CompletableFuture<>();
    private final CompletableFuture<Outcome> outcome = new CompletableFuture<>();
    private final CompletableFuture<Void> finished = new CompletableFuture<>();

    private HeldCall() {
    }

    /**
     * Начинает вызов на своём потоке и ждёт, пока circuit breaker его пропустит.
     *
     * @throws CircuitBreakerOpenException если circuit breaker вызов не пропустил
     */
    static HeldCall start(CircuitBreaker breaker) throws Exception {
        HeldCall call = new HeldCall();
        Thread.ofVirtual().start(() -> call.run(breaker));
        try {
            call.admitted.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof RuntimeException rejected ? rejected : e;
        }
        return call;
    }

    void succeed() throws Exception {
        end(Outcome.SUCCESS);
    }

    /** Учтённая неудача. */
    void fail() throws Exception {
        end(Outcome.FAILURE);
    }

    void failNeutral() throws Exception {
        end(Outcome.NEUTRAL);
    }

    /** Отпускает вызов с выбранным исходом и ждёт, пока {@code execute} вернёт управление. */
    private void end(Outcome chosen) throws Exception {
        outcome.complete(chosen);
        finished.get(10, TimeUnit.SECONDS);
    }

    private void run(CircuitBreaker breaker) {
        try {
            breaker.execute(() -> {
                admitted.complete(null);
                return switch (outcome.get(10, TimeUnit.SECONDS)) {
                    case SUCCESS -> "ok";
                    case FAILURE -> throw new IllegalStateException("backend failure");
                    case NEUTRAL -> throw new NeutralFailure();
                };
            }, CircuitBreakerTestSupport::countsAsFailure);
        } catch (Throwable thrown) { // NOSONAR - the end the test chose, or a rejection before admission
            admitted.completeExceptionally(thrown);
        } finally {
            finished.complete(null);
        }
    }
}
