package com.onec.log.server.health;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("HealthCheckBudget")
class HealthCheckBudgetTest {

    @ParameterizedTest
    @DisplayName("бюджет делится между нодами")
    @CsvSource({
            "5, 1, 4000",
            "5, 2, 2000",
            "5, 4, 1000",
            "30, 3, 8000",
    })
    void splitsTheBudgetAcrossNodes(long totalSec, int attempts, long expectedMs) {
        assertThat(HealthCheckBudget.perAttempt(totalSec, attempts))
                .isEqualTo(Duration.ofMillis(expectedMs));
    }

    @Test
    @DisplayName("перебор укладывается в общий бюджет, пока не сработала нижняя граница")
    void attemptsFitIntoTheTotalBudget() {
        // Смысл правки: раньше каждой ноде доставался весь бюджет цикла, поэтому первая же нода,
        // упавшая по таймауту, не оставляла времени остальным.
        long totalSec = 5;
        int nodes = 4;

        Duration perNode = HealthCheckBudget.perAttempt(totalSec, nodes);

        // Строго меньше, а не «не больше»: ровное деление упиралось бы в бюджет вплотную, и любая
        // накладная миллисекунда снова дала бы DOWN(timeout).
        assertThat(perNode.multipliedBy(nodes)).isLessThan(Duration.ofSeconds(totalSec));
    }

    @Test
    @DisplayName("нижняя граница не даёт таймауту выродиться на длинном списке нод")
    void appliesAFloorForLongNodeLists() {
        // 4000 / 50 = 80 мс — не хватит даже на TCP-рукопожатие. Отдаём 500 мс и полагаемся на
        // внешний таймаут цикла: при таком числе нод перебор честно не укладывается.
        assertThat(HealthCheckBudget.perAttempt(5, 50)).isEqualTo(Duration.ofMillis(500));
    }

    @ParameterizedTest
    @DisplayName("некорректное число попыток трактуется как одна")
    @CsvSource({"0", "-1"})
    void treatsNonPositiveAttemptsAsOne(int attempts) {
        assertThat(HealthCheckBudget.perAttempt(5, attempts)).isEqualTo(Duration.ofSeconds(4));
    }
}
