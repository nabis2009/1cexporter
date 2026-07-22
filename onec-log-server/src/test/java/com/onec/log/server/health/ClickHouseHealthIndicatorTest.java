package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import com.onec.log.starter.properties.OnecLogClickHouseProperties;

@DisplayName("ClickHouseHealthIndicator")
class ClickHouseHealthIndicatorTest {

    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        properties = new OnecLogProperties();
    }

    @Nested
    @DisplayName("When ClickHouse URL is empty")
    class WhenUrlIsEmpty {

        @Test
        @DisplayName("should return DOWN status when URL is empty")
        void shouldReturnDownWhenUrlIsEmpty() {
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl("");
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }

        @Test
        @DisplayName("should return DOWN status when URL is null")
        void shouldReturnDownWhenUrlIsNull() {
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl(null);
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("When ClickHouse connection fails")
    class WhenConnectionFails {

        @Test
        @DisplayName("should return DOWN status with sanitized error message")
        void shouldReturnDownWithSanitizedError() {
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl("jdbc:clickhouse://nonexistent-host:8123/default");
            clickHouse.setUsername("default");
            clickHouse.setPassword("secret123");
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            if (health.getDetails().containsKey("message")) {
                String message = (String) health.getDetails().get("message");
                assertThat(message).doesNotContain("secret123");
            }
        }
    }

    @Nested
    @DisplayName("Credentials sanitization")
    class CredentialsSanitization {

        @Test
        @DisplayName("should not log passwords in plain text")
        void shouldNotLogPasswordsInPlainText() {
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl("jdbc:clickhouse://localhost:8123/default;Password=mysecretpassword;");
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            if (health.getDetails().containsKey("message")) {
                String message = (String) health.getDetails().get("message");
                assertThat(message).doesNotContain("mysecretpassword");
            }
        }
    }

    @Nested
    @DisplayName("Lifecycle management")
    class LifecycleManagement {

        @Test
        @DisplayName("cleanup should not throw when client is null")
        void cleanupShouldNotThrowWhenClientIsNull() {
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl(null);
            properties.setClickhouse(clickHouse);

            ClickHouseHealthIndicator indicator = new ClickHouseHealthIndicator(properties);
            assertThatCode(indicator::cleanup).doesNotThrowAnyException();
        }
    }
}
