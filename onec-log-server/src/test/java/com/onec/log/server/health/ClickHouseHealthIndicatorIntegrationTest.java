package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import com.onec.log.testkit.AbstractClickHouseE2ETest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import static org.assertj.core.api.Assertions.assertThat;
import com.onec.log.starter.properties.OnecLogClickHouseProperties;

@DisplayName("ClickHouseHealthIndicator Integration Tests")
class ClickHouseHealthIndicatorIntegrationTest extends AbstractClickHouseE2ETest {

    @Nested
    @DisplayName("With running ClickHouse")
    class WithRunningClickHouse {

        @Test
        @DisplayName("should return UP status when connection succeeds")
        void shouldReturnUpWhenConnectionSucceeds() {
            OnecLogProperties properties = new OnecLogProperties();
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl(getClickHouseJdbcUrl());
            clickHouse.setUsername("default");
            clickHouse.setPassword("test");
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsKey("database");
        }

        @Test
        @DisplayName("should include database name in details")
        void shouldIncludeDatabaseNameInDetails() {
            OnecLogProperties properties = new OnecLogProperties();
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl(getClickHouseJdbcUrl());
            clickHouse.setUsername("default");
            clickHouse.setPassword("test");
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getDetails()).containsEntry("database", "default");
        }

        @Test
        @DisplayName("cleanup stops the refresh but keeps the last snapshot readable")
        void shouldProperlyCleanupAndReconnect() {
            OnecLogProperties properties = new OnecLogProperties();
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl(getClickHouseJdbcUrl());
            clickHouse.setUsername("default");
            clickHouse.setPassword("test");
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);

            // Именно startedHealth, а не refreshedHealth: тест проверяет сам cleanup(), поэтому
            // индикатор обязан быть живым к моменту вызова.
            HealthIndicatorTestSupport.startedHealth(indicator);
            indicator.cleanup();
            Health healthAfterCleanup = indicator.health();

            // После cleanup фоновое обновление остановлено, но последний снимок остаётся доступным:
            // health() к бэкенду не ходит и падать на закрытом пуле ему не на чем.
            assertThat(healthAfterCleanup.getStatus()).isEqualTo(Status.UP);
        }
    }

    @Nested
    @DisplayName("With wrong credentials")
    class WithWrongCredentials {

        @Test
        @DisplayName("should return DOWN with authentication error")
        void shouldReturnDownWithAuthError() {
            OnecLogProperties properties = new OnecLogProperties();
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl(getClickHouseJdbcUrl());
            clickHouse.setUsername("default");
            clickHouse.setPassword("wrongpassword");
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isIn(Status.DOWN, Status.UNKNOWN);
        }
    }
}
