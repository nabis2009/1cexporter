package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import com.zaxxer.hikari.HikariDataSource;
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
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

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
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Test
    @DisplayName("строка подключения кодируется так же, как у экспортёра")
    void connectionStringIsEncodedLikeTheExporters() {
        // Индикатор собирал строку собственным кодом, без кодирования. После перехода экспортёра на
        // процентное кодирование это дало бы расхождение: экспорт с таким паролем работает, а health
        // по тем же креденшелам уходит в DOWN — хуже, чем прежняя одинаковая поломка у обоих.
        OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
        clickHouse.setEnabled(true);
        clickHouse.setUrl("jdbc:clickhouse://host:8123");
        clickHouse.setUsername("user");
        clickHouse.setPassword("pass;word");
        properties.setClickhouse(clickHouse);

        String connectionString = new ClickHouseHealthIndicator(properties).buildConnectionString();

        assertThat(connectionString).isEqualTo(
                "jdbc:clickhouse://host:8123;User=user;Password=pass%3Bword;Database=system;");
    }

    @Nested
    @DisplayName("Pool isolation")
    class PoolIsolation {

        @Test
        @DisplayName("health uses its own small pool and never touches ClickHouseClient's shared pools")
        void healthUsesItsOwnPool() {
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl("jdbc:clickhouse://host:8123/logs");
            properties.setClickhouse(clickHouse);

            HikariDataSource dataSource = new ClickHouseHealthIndicator(properties).createClient();

            // Пулы ClickHouseClient общие на пару (URL, база), и создаёт пул первый пришедший.
            // Индикатор поднимается вместе с контекстом и вполне может опередить экспортёры, оставив
            // им свои настройки — ровно тот класс дефектов, который чинили в #10.
            assertThat(dataSource.getPoolName()).isEqualTo("ClickHouseHealthPool");
            assertThat(dataSource.getMaximumPoolSize()).isEqualTo(2);
            assertThat(dataSource.getMinimumIdle()).isZero();
            assertThat(dataSource.getInitializationFailTimeout()).isEqualTo(-1);
            assertThat(dataSource.getJdbcUrl()).isEqualTo("jdbc:clickhouse://host:8123/logs");
            dataSource.close();
        }

        @Test
        @DisplayName("falls back to the system database when the URL has none")
        void fallsBackToSystemDatabase() {
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl("jdbc:clickhouse://host:8123");
            properties.setClickhouse(clickHouse);

            HikariDataSource dataSource = new ClickHouseHealthIndicator(properties).createClient();

            // Раньше ветка сравнивала extractDatabaseName(...) с null и потому не срабатывала
            // никогда: проверка живости ходила в рабочую базу вместо системной.
            assertThat(dataSource.getJdbcUrl()).isEqualTo("jdbc:clickhouse://host:8123/system");
            dataSource.close();
        }

        @Test
        @DisplayName("keeps the database from the URL, so the reported detail does not change")
        void keepsDatabaseFromUrl() {
            OnecLogClickHouseProperties clickHouse = new OnecLogClickHouseProperties();
            clickHouse.setEnabled(true);
            clickHouse.setUrl("jdbc:clickhouse://host:8123/default");
            properties.setClickhouse(clickHouse);

            HikariDataSource dataSource = new ClickHouseHealthIndicator(properties).createClient();

            assertThat(dataSource.getJdbcUrl()).isEqualTo("jdbc:clickhouse://host:8123/default");
            dataSource.close();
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
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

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
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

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
