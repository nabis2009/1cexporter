package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.testkit.AbstractClickHouseE2ETest;
import com.onec.log.testkit.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.onec.log.starter.properties.OnecLogClickHouseProperties;
import com.onec.log.starter.properties.OnecLogElasticSearchProperties;

@SuppressWarnings({"java:S2068", "resource"})
class StorageFactoryIntegrationTest extends AbstractClickHouseE2ETest {

    @Container
    protected static final ElasticsearchContainer elasticsearchContainer = new ElasticsearchContainer(TestContainerImages.elasticsearch())
            .withPassword(TestContainerImages.ELASTICSEARCH_TEST_PASSWORD)
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    protected static String getElasticsearchUrl() {
        if (!elasticsearchContainer.isRunning()) {
            throw new IllegalStateException("Elasticsearch container is not running");
        }
        return "https://" + elasticsearchContainer.getHttpHostAddress();
    }


    @Test
    void clickHouseStorageFactoryCreatesWorkingStorage() throws Exception {
        OnecLogClickHouseProperties config = new OnecLogClickHouseProperties();
        config.setUrl(getClickHouseJdbcUrl());
        config.setUsername("default");
        config.setPassword(CLICKHOUSE_TEST_PASSWORD);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            try (EventLogWriter storage = factory.createStorage("integration_test_db")) {
                assertThat(storage).isInstanceOf(ClickHouseStorage.class);
                assertThat(storage).isNotNull();
            }
        }
    }

    @Test
    void clickHouseStorageFactoryBuildsCorrectConnectionStringWithDatabaseInUrl() {
        OnecLogClickHouseProperties config = new OnecLogClickHouseProperties();
        config.setUrl(getClickHouseJdbcUrl()); // URL already contains /default
        config.setUsername("default");
        config.setPassword(CLICKHOUSE_TEST_PASSWORD);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String connectionString = factory.buildConnectionString("test_db");

            // When URL already has database in path, Database= param should NOT be added
            assertThat(connectionString)
                    .contains("jdbc:clickhouse://")
                    .contains("User=default")
                    .contains("Password=" + CLICKHOUSE_TEST_PASSWORD)
                    .doesNotContain("Database=");
        }
    }

    @Test
    void clickHouseStorageFactoryBuildsCorrectConnectionStringWithoutDatabaseInUrl() {
        String urlWithoutDb = "jdbc:clickhouse://" + clickHouseContainer.getHost()
                + ":" + clickHouseContainer.getMappedPort(8123);

        OnecLogClickHouseProperties config = new OnecLogClickHouseProperties();
        config.setUrl(urlWithoutDb);
        config.setUsername("default");
        config.setPassword(CLICKHOUSE_TEST_PASSWORD);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            String connectionString = factory.buildConnectionString("test_db");

            assertThat(connectionString)
                    .contains("jdbc:clickhouse://")
                    .contains("User=default")
                    .contains("Password=" + CLICKHOUSE_TEST_PASSWORD)
                    .contains("Database=test_db");
        }
    }

    @Test
    void elasticSearchStorageFactoryCreatesWorkingStorage() throws Exception {
        ElasticSearchNode node = new ElasticSearchNode(
                getElasticsearchUrl(), AuthenticationType.BASIC, null, null,
                TestContainerImages.ELASTICSEARCH_TEST_USERNAME, TestContainerImages.ELASTICSEARCH_TEST_PASSWORD, false);

        OnecLogElasticSearchProperties config = new OnecLogElasticSearchProperties();
        config.setNodes(List.of(node));
        config.setSeparation("D");
        config.setMaximumRetries(3);
        config.setMaxRetryTimeoutSec(30);

        ElasticSearchStorageFactoryBean factory = new ElasticSearchStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("integration_test_index")) {
            assertThat(storage).isInstanceOf(ElasticSearchStorage.class);
            assertThat(storage).isNotNull();
        }
    }

    @Test
    void clickHouseStorageFactoryRejectsInvalidDatabaseName() {
        OnecLogClickHouseProperties config = new OnecLogClickHouseProperties();
        config.setUrl(getClickHouseJdbcUrl());

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            assertThatThrownBy(() -> factory.createStorage("db;DROP TABLE users"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid database name");

            assertThatThrownBy(() -> factory.createStorage("db=malicious"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid database name");

            assertThatThrownBy(() -> factory.createStorage("-starts-with-hyphen"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid database name");

            assertThatThrownBy(() -> factory.createStorage("ends-with-hyphen-"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid database name");

            assertThatThrownBy(() -> factory.createStorage(""))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("cannot be null or blank");

            assertThatThrownBy(() -> factory.createStorage(null))
                    .isInstanceOf(NullPointerException.class);
        }
    }

    @Test
    void clickHouseStorageFactoryAcceptsValidDatabaseNames() throws Exception {
        OnecLogClickHouseProperties config = new OnecLogClickHouseProperties();
        config.setUrl(getClickHouseJdbcUrl());
        config.setUsername("default");
        config.setPassword(CLICKHOUSE_TEST_PASSWORD);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ClickHouseStorageFactoryBean factory = new ClickHouseStorageFactoryBean(config, null, executor);

            // Single character
            try (EventLogWriter storage = factory.createStorage("a")) {
                assertThat(storage).isNotNull();
            }

            // With hyphens in the middle
            try (EventLogWriter storage = factory.createStorage("onec-log-prod")) {
                assertThat(storage).isNotNull();
            }

            // Underscore style
            try (EventLogWriter storage = factory.createStorage("onec_log_prod")) {
                assertThat(storage).isNotNull();
            }
        }
    }
}
