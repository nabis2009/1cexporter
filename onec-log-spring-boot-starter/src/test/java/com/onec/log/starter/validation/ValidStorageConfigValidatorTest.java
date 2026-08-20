package com.onec.log.starter.validation;

import com.onec.log.starter.OnecLogAutoConfiguration;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ValidStorageConfigValidatorTest {

    @TempDir
    Path tempDir;

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OnecLogAutoConfiguration.class));

    private String clstFolder() {
        return "onec.log.clst-folders[0].folder=" + tempDir;
    }

    // --- ClickHouse ---

    @Test
    void clickHouseEnabledWithValidJdbcUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.clickhouse.enabled=true",
                        "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getClickhouse().isEnabled()).isTrue();
                });
    }

    @Test
    void clickHouseEnabledWithoutUrlFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.clickhouse.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url is required when storage is enabled");
                });
    }

    @Test
    void clickHouseEnabledWithInvalidUrlFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.clickhouse.enabled=true",
                        "onec.log.clickhouse.url=not-a-url"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url must be a valid URL");
                });
    }

    @Test
    void clickHouseEnabledWithHttpUrlFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.clickhouse.enabled=true",
                        "onec.log.clickhouse.url=http://localhost:8123"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url must be a valid URL");
                });
    }

    @Test
    void clickHouseDisabledWithNoUrlPasses() {
        this.contextRunner
                .withPropertyValues("onec.log.clickhouse.enabled=false")
                .run(context -> assertThat(context).hasNotFailed());
    }

    // --- Elasticsearch ---

    @Test
    void elasticsearchEnabledWithValidUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.elasticsearch.enabled=true",
                        "onec.log.elasticsearch.url=http://localhost:9200"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getElasticsearch().isEnabled()).isTrue();
                });
    }

    @Test
    void elasticsearchEnabledWithNodesAndNoUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.elasticsearch.enabled=true",
                        "onec.log.elasticsearch.nodes[0].host=http://node1:9200"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void elasticsearchEnabledWithoutUrlAndNodesFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.elasticsearch.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url is required when storage is enabled");
                });
    }

    @Test
    void elasticsearchEnabledWithInvalidUrlFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.elasticsearch.enabled=true",
                        "onec.log.elasticsearch.url=not-a-url"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url must be a valid URL");
                });
    }

    @Test
    void elasticsearchDisabledWithNoUrlPasses() {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.enabled=false")
                .run(context -> assertThat(context).hasNotFailed());
    }

    // --- OpenSearch ---

    @Test
    void opensearchEnabledWithValidUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.opensearch.enabled=true",
                        "onec.log.opensearch.url=https://localhost:9200"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void opensearchEnabledWithoutUrlAndNodesFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.opensearch.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url is required when storage is enabled");
                });
    }

    // --- Logstash ---

    @Test
    void logstashEnabledWithValidUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.logstash.enabled=true",
                        "onec.log.logstash.url=http://localhost:8080"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }

    /**
     * The documented form (docs/CONFIGURATION.md: "host:port, e.g. localhost:5044"). It failed startup
     * before 2.8 because the annotation carried the default {http, https} scheme set.
     */
    @Test
    void logstashEnabledWithHostPortUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.logstash.enabled=true",
                        "onec.log.logstash.url=localhost:5044"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void logstashEnabledWithTcpSchemeUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.logstash.enabled=true",
                        "onec.log.logstash.url=tcp://localhost:5044"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void logstashEnabledWithoutUrlAndNodesFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.logstash.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url is required when storage is enabled");
                });
    }

    @Test
    void logstashEnabledWithNodesAndNoUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.logstash.enabled=true",
                        "onec.log.logstash.nodes[0].host=http://logstash1:8080"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }

    // --- Loki ---

    @Test
    void lokiEnabledWithValidUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.loki.enabled=true",
                        "onec.log.loki.url=http://localhost:3100"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getLoki().isEnabled()).isTrue();
                });
    }

    @Test
    void lokiEnabledWithInvalidUrlFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.loki.enabled=true",
                        "onec.log.loki.url=not-a-url"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url must be a valid URL");
                });
    }

    @Test
    void lokiEnabledWithoutUrlAndNodesFails() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.loki.enabled=true"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("url is required when storage is enabled");
                });
    }

    @Test
    void lokiEnabledWithNodesAndNoUrlPasses() {
        this.contextRunner
                .withPropertyValues(
                        clstFolder(),
                        "onec.log.loki.enabled=true",
                        "onec.log.loki.nodes[0].host=http://loki1:3100"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void lokiDisabledWithNoUrlPasses() {
        this.contextRunner
                .withPropertyValues("onec.log.loki.enabled=false")
                .run(context -> assertThat(context).hasNotFailed());
    }

    // --- All disabled (default) ---

    @Test
    void allStoragesDisabledByDefaultPasses() {
        this.contextRunner
                .run(context -> assertThat(context).hasNotFailed());
    }
}
