package com.onec.log.starter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import com.onec.log.starter.properties.OnecLogClickHouseProperties;

@ExtendWith(MockitoExtension.class)
class ClickHouseStorageFactoryBeanTest {

    @Mock
    private OnecLogClickHouseProperties config;

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            assertThatThrownBy(() -> factory.createStorage(null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("databaseName must not be null");
        }
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            assertThatThrownBy(() -> factory.createStorage("   "))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Database name cannot be null or blank");
        }
    }

    @Test
    void constructorWithNullConfigThrowsException() {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThatThrownBy(() -> new ClickHouseStorageFactoryBean(null, null, executor))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("config must not be null");
        }
    }

    @Test
    void constructorWithNullExecutorThrowsException() {
        assertThatThrownBy(() -> new ClickHouseStorageFactoryBean(config, null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("executorService must not be null");
    }

    @Test
    void buildConnectionStringWithUsernameAndPassword() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://localhost:8123");
        when(config.getUsername()).thenReturn("admin");
        when(config.getPassword()).thenReturn("secret");

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("mydb");

            assertThat(result)
                    .contains("jdbc:clickhouse://localhost:8123;")
                    .contains("User=admin;")
                    .contains("Password=secret;")
                    .contains("Database=mydb;");
        }
    }

    @Test
    void buildConnectionStringWithoutCredentials() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://localhost:8123");
        when(config.getUsername()).thenReturn(null);
        when(config.getPassword()).thenReturn(null);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("testdb");

            assertThat(result)
                    .isEqualTo("jdbc:clickhouse://localhost:8123;Database=testdb;");
        }
    }

    @Test
    void buildConnectionStringWithEmptyCredentials() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://localhost:8123");
        when(config.getUsername()).thenReturn("");
        when(config.getPassword()).thenReturn("");

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("testdb");

            assertThat(result)
                    .isEqualTo("jdbc:clickhouse://localhost:8123;Database=testdb;")
                    .doesNotContain("User=")
                    .doesNotContain("Password=");
        }
    }

    @Test
    void buildConnectionStringWithTrailingSemicolon() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://localhost:8123;");
        when(config.getUsername()).thenReturn("user");
        when(config.getPassword()).thenReturn(null);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("db1");

            assertThat(result)
                    .startsWith("jdbc:clickhouse://localhost:8123;")
                    .doesNotContain(";;")
                    .contains("User=user;")
                    .contains("Database=db1;");
        }
    }

    @Test
    void buildConnectionStringWithNullUrl() {
        when(config.getUrl()).thenReturn(null);
        when(config.getUsername()).thenReturn("admin");
        when(config.getPassword()).thenReturn("pass");

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("mydb");

            assertThat(result)
                    .isEqualTo("User=admin;Password=pass;Database=mydb;");
        }
    }

    @Test
    void buildConnectionStringWithEmptyUrl() {
        when(config.getUrl()).thenReturn("");
        when(config.getUsername()).thenReturn(null);
        when(config.getPassword()).thenReturn("secret");

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("testdb");

            assertThat(result)
                    .isEqualTo("Password=secret;Database=testdb;");
        }
    }

    @Test
    void buildConnectionStringWithOnlyUsernameNoPassword() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://host:9000");
        when(config.getUsername()).thenReturn("readonly");
        when(config.getPassword()).thenReturn(null);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("analytics");

            assertThat(result)
                    .isEqualTo("jdbc:clickhouse://host:9000;User=readonly;Database=analytics;");
        }
    }

    @Test
    void buildConnectionStringWithOnlyPasswordNoUsername() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://host:9000");
        when(config.getUsername()).thenReturn(null);
        when(config.getPassword()).thenReturn("token123");

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("logs");

            assertThat(result)
                    .isEqualTo("jdbc:clickhouse://host:9000;Password=token123;Database=logs;");
        }
    }

    @Test
    void buildConnectionStringEscapesSemicolonInPassword() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://localhost:8123");
        when(config.getUsername()).thenReturn("admin");
        when(config.getPassword()).thenReturn("pass;word");

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("mydb");

            assertThat(result)
                    .contains("Password=pass\\;word;")
                    .contains("User=admin;");
        }
    }

    @Test
    void buildConnectionStringEscapesEqualsInPassword() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://localhost:8123");
        when(config.getUsername()).thenReturn("admin");
        when(config.getPassword()).thenReturn("pass=word");

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("mydb");

            assertThat(result)
                    .contains("Password=pass\\=word;");
        }
    }

    @Test
    void buildConnectionStringEscapesSpecialCharsInUsername() {
        when(config.getUrl()).thenReturn("jdbc:clickhouse://localhost:8123");
        when(config.getUsername()).thenReturn("user;name=test");
        when(config.getPassword()).thenReturn("secret");

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String result = factory.buildConnectionString("mydb");

            assertThat(result)
                    .contains("User=user\\;name\\=test;");
        }
    }

    @Test
    void escapeConnectionStringValueNoSpecialChars() {
        assertThat(ClickHouseStorageFactoryBean.escapeConnectionStringValue("simple"))
                .isEqualTo("simple");
    }

    @Test
    void escapeConnectionStringValueWithSemicolon() {
        assertThat(ClickHouseStorageFactoryBean.escapeConnectionStringValue("a;b"))
                .isEqualTo("a\\;b");
    }

    @Test
    void escapeConnectionStringValueWithEquals() {
        assertThat(ClickHouseStorageFactoryBean.escapeConnectionStringValue("a=b"))
                .isEqualTo("a\\=b");
    }

    @Test
    void escapeConnectionStringValueWithBoth() {
        assertThat(ClickHouseStorageFactoryBean.escapeConnectionStringValue("a;b=c"))
                .isEqualTo("a\\;b\\=c");
    }

    @Test
    void escapeConnectionStringValueWithBackslash() {
        assertThat(ClickHouseStorageFactoryBean.escapeConnectionStringValue("a\\b"))
                .isEqualTo("a\\\\b");
    }

    @Test
    void escapeConnectionStringValueWithBackslashAndSemicolon() {
        assertThat(ClickHouseStorageFactoryBean.escapeConnectionStringValue("a\\;b"))
                .isEqualTo("a\\\\\\;b");
    }
}
