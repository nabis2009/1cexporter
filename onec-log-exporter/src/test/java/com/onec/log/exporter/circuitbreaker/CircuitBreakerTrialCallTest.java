package com.onec.log.exporter.circuitbreaker;

import com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.TestError;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.failCalls;
import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.failNeutral;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab #125: каждый пробный вызов кончается ровно одним исходом в своём эпизоде HALF_OPEN.
 *
 * <p>Прежде пробное разрешение тратилось на каждый пропущенный вызов, а вернуть его было нечем: вызов с
 * нейтральным исходом (4xx у HTTP-хранилищ) или с {@link Error} не давал ни удачи, ни учтённой неудачи. Когда так
 * уходили все разрешения, circuit breaker оставался в HALF_OPEN и отвергал каждый вызов, пока его не пересоздадут.
 * Счёт проб к тому же принимал исходы вызовов, пропущенных до размыкания.
 */
@DisplayName("CircuitBreaker — исход пробного вызова (#125)")
class CircuitBreakerTrialCallTest {

    private static final Duration WAIT = Duration.ofMillis(50);

    @Test
    @DisplayName("Нейтральный исход пробы возвращает её: следующие вызовы пропускаются, и circuit breaker закрывается")
    void neutralTrialHandsItsTrialCallBack() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait(2);

        failNeutral(breaker);
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState());

        assertEquals("ok", breaker.execute(() -> "ok"));
        assertEquals("ok", breaker.execute(() -> "ok"));
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    @Test
    @DisplayName("Сентинел: учтённая неудача пробы размыкает, и пробы снова пускаются только после ожидания")
    void countedTrialFailureReopensUntilWaitElapses() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait(2);

        failCalls(breaker, 1);
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
        assertThrows(CircuitBreakerOpenException.class, () -> breaker.execute(() -> "too early"));

        Thread.sleep(WAIT.multipliedBy(2)); // NOSONAR - testing time-based transition
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.execute(breaker::getState));
    }

    @Test
    @DisplayName("Две пробы разом — удача и нейтральный исход: следующая удача закрывает circuit breaker")
    void trialsEndingInSuccessAndNeutralTogether() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait(2);
        HeldCall first = HeldCall.start(breaker);
        HeldCall second = HeldCall.start(breaker);

        first.succeed();
        second.failNeutral();

        assertEquals("ok", breaker.execute(() -> "ok"));
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    @Test
    @DisplayName("Вызов, отвергнутый при занятой пробе, не занимает её после возврата")
    void rejectedCallDoesNotTakeHandedBackTrial() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait(1);
        HeldCall trial = HeldCall.start(breaker);
        assertThrows(CircuitBreakerOpenException.class, () -> breaker.execute(() -> "rejected"));

        trial.failNeutral();

        assertEquals("ok", breaker.execute(() -> "ok"));
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    @Test
    @DisplayName("Исключение вызова, отвергнутого при занятых пробах, называет HALF_OPEN, а не OPEN")
    void rejectionWhileTrialsAreTakenNamesHalfOpen() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait(1);
        HeldCall trial = HeldCall.start(breaker);

        var rejected = assertThrows(CircuitBreakerOpenException.class, () -> breaker.execute(() -> "rejected"));

        assertTrue(rejected.getMessage().contains("HALF_OPEN"), rejected::getMessage);
        trial.succeed();
    }

    @Test
    @DisplayName("Error в пробе — учтённая неудача: circuit breaker размыкается")
    void errorInTrialReopens() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait(2);

        assertThrows(TestError.class, () -> breaker.execute(() -> {
            throw new TestError();
        }));

        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
    }

    @Test
    @DisplayName("Error в CLOSED идёт в порог неудач")
    void errorInClosedCountsTowardThreshold() {
        CircuitBreaker breaker = CircuitBreaker.builder("test").failureThreshold(2).build();

        for (int i = 0; i < 2; i++) {
            assertThrows(TestError.class, () -> breaker.execute(() -> {
                throw new TestError();
            }));
        }

        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
    }

    @Test
    @DisplayName("Error идёт через тот же предикат: отклонённый предикатом — нейтральный исход")
    void errorGoesThroughThePredicate() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait(1);

        assertThrows(TestError.class, () -> breaker.execute(() -> {
            throw new TestError();
        }, _ -> false));

        assertEquals("ok", breaker.execute(() -> "ok"));
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    @Test
    @DisplayName("Поздняя удача вызова, пропущенного до размыкания, на счёт проб не идёт")
    void lateSuccessOfCallLetThroughBeforeOpeningDoesNotCount() throws Exception {
        CircuitBreaker breaker = breaker(2);
        HeldCall early = HeldCall.start(breaker);
        openAndWait(breaker);
        breaker.execute(() -> "trial");

        early.succeed();

        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState(), "закрыла бы только вторая проба");
    }

    @Test
    @DisplayName("Поздняя неудача вызова, пропущенного до размыкания, circuit breaker не размыкает")
    void lateFailureOfCallLetThroughBeforeOpeningDoesNotReopen() throws Exception {
        CircuitBreaker breaker = breaker(2);
        HeldCall early = HeldCall.start(breaker);
        openAndWait(breaker);
        breaker.execute(() -> "trial");

        early.fail();

        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState());
    }

    @Test
    @DisplayName("Поздняя удача пробы прошлого эпизода на счёт нового не идёт")
    void lateSuccessOfEarlierEpisodeTrialDoesNotCount() throws Exception {
        CircuitBreaker breaker = openWithElapsedWait(2);
        HeldCall earlierTrial = HeldCall.start(breaker);
        failCalls(breaker, 1);
        Thread.sleep(WAIT.multipliedBy(2)); // NOSONAR - testing time-based transition
        breaker.execute(() -> "trial");

        earlierTrial.succeed();

        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState(), "закрыла бы только вторая проба");
    }

    /**
     * Защита возврата пробы, а не дефекта: прежде нейтральный исход не возвращал ничего. Возврат без сверки
     * эпизода отдал бы пробу, которую вызов, пропущенный ещё в CLOSED, не брал, и проб стало бы больше
     * разрешённого.
     */
    @Test
    @DisplayName("Поздний нейтральный исход вызова, пропущенного до размыкания, лишней пробы не выдаёт")
    void lateNeutralOfCallLetThroughBeforeOpeningFreesNoTrial() throws Exception {
        CircuitBreaker breaker = breaker(1);
        HeldCall early = HeldCall.start(breaker);
        openAndWait(breaker);
        HeldCall trial = HeldCall.start(breaker);

        early.failNeutral();

        assertThrows(CircuitBreakerOpenException.class, () -> breaker.execute(() -> "second trial"));
        trial.succeed();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    private static CircuitBreaker breaker(int trialCalls) {
        return CircuitBreaker.builder("test")
                .failureThreshold(1)
                .waitDurationInOpenState(WAIT)
                .permittedCallsInHalfOpen(trialCalls)
                .build();
    }

    /** Разомкнут, ожидание истекло: следующий вызов станет пробой. */
    private static CircuitBreaker openWithElapsedWait(int trialCalls) throws InterruptedException {
        CircuitBreaker breaker = breaker(trialCalls);
        openAndWait(breaker);
        return breaker;
    }

    private static void openAndWait(CircuitBreaker breaker) throws InterruptedException {
        failCalls(breaker, 1);
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
        Thread.sleep(WAIT.multipliedBy(2)); // NOSONAR - testing time-based transition
    }
}
