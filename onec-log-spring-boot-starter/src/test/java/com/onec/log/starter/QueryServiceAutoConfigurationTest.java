package com.onec.log.starter;

import com.onec.log.core.EventLogQueryService;
import com.onec.log.exporter.clickhouse.ClickHouseEventLogQueryService;
import com.onec.log.exporter.elasticsearch.ElasticSearchEventLogQueryService;
import com.onec.log.exporter.opensearch.OpenSearchEventLogQueryService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class QueryServiceAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(QueryServiceAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    @Test
    void clickHouseOnlyAvailable_primaryIsClickHouse() {
        contextRunner
                .withUserConfiguration(ClickHouseQueryServiceConfig.class)
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ClickHouseEventLogQueryService.class);
                });
    }

    @Test
    void elasticsearchOnlyAvailable_primaryIsElasticsearch() {
        contextRunner
                .withUserConfiguration(ElasticSearchQueryServiceConfig.class)
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ElasticSearchEventLogQueryService.class);
                });
    }

    @Test
    void openSearchOnlyAvailable_primaryIsOpenSearch() {
        contextRunner
                .withUserConfiguration(OpenSearchQueryServiceConfig.class)
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(OpenSearchEventLogQueryService.class);
                });
    }

    @Test
    void allThreeAvailable_noPreference_fallbackToClickHouse() {
        contextRunner
                .withUserConfiguration(AllQueryServicesConfig.class)
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ClickHouseEventLogQueryService.class);
                });
    }

    @Test
    void allThreeAvailable_preferElasticsearch_primaryIsElasticsearch() {
        contextRunner
                .withUserConfiguration(AllQueryServicesConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=ELASTICSEARCH")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ElasticSearchEventLogQueryService.class);
                });
    }

    @Test
    void allThreeAvailable_preferOpenSearch_primaryIsOpenSearch() {
        contextRunner
                .withUserConfiguration(AllQueryServicesConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=OPENSEARCH")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(OpenSearchEventLogQueryService.class);
                });
    }

    @Test
    void preferOpenSearch_openSearchUnavailable_fallbackToClickHouse() {
        contextRunner
                .withUserConfiguration(ClickHouseQueryServiceConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=OPENSEARCH")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ClickHouseEventLogQueryService.class);
                });
    }

    @Test
    void preferLogstash_fallbackToAvailable() {
        contextRunner
                .withUserConfiguration(ElasticSearchQueryServiceConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=LOGSTASH")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ElasticSearchEventLogQueryService.class);
                });
    }

    @Test
    void preferNone_fallbackToAvailable() {
        contextRunner
                .withUserConfiguration(ElasticSearchQueryServiceConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=NONE")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ElasticSearchEventLogQueryService.class);
                });
    }

    @Test
    void invalidPreferredStorage_contextFailsToStart() {
        contextRunner
                .withUserConfiguration(ClickHouseQueryServiceConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=INVALID")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void noBackendAvailable_noPrimaryBean() {
        contextRunner
                .run(context -> {
                    assertThat(context.getBeanNamesForType(ClickHouseEventLogQueryService.class)).isEmpty();
                    assertThat(context.getBeanNamesForType(ElasticSearchEventLogQueryService.class)).isEmpty();
                    assertThat(context.getBeanNamesForType(OpenSearchEventLogQueryService.class)).isEmpty();
                    assertThat(context).doesNotHaveBean("primaryEventLogQueryService");
                });
    }

    @Test
    void preferredStoragePropertyDefaultIsNull() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(OnecLogProperties.class);
            var properties = context.getBean(OnecLogProperties.class);
            assertThat(properties.getQuery().getPreferredStorage()).isNull();
        });
    }

    @Test
    void clickHouseAndElasticsearchAvailable_noPreference_fallbackToClickHouse() {
        contextRunner
                .withUserConfiguration(ClickHouseAndElasticSearchConfig.class)
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ClickHouseEventLogQueryService.class);
                });
    }

    @Test
    void elasticsearchAndOpenSearchAvailable_noPreference_fallbackToElasticsearch() {
        contextRunner
                .withUserConfiguration(ElasticSearchAndOpenSearchConfig.class)
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ElasticSearchEventLogQueryService.class);
                });
    }

    @Test
    void preferLoki_fallbackToAvailable() {
        contextRunner
                .withUserConfiguration(ClickHouseQueryServiceConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=LOKI")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ClickHouseEventLogQueryService.class);
                });
    }

    @Test
    void preferAlloy_fallbackToAvailable() {
        contextRunner
                .withUserConfiguration(OpenSearchQueryServiceConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=ALLOY")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(OpenSearchEventLogQueryService.class);
                });
    }

    @Test
    void preferClickHouse_clickHouseAvailable_primaryIsClickHouse() {
        contextRunner
                .withUserConfiguration(AllQueryServicesConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=CLICKHOUSE")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ClickHouseEventLogQueryService.class);
                });
    }

    @Test
    void circuitBreakerDefaultProperties() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(OnecLogProperties.class);
            var props = context.getBean(OnecLogProperties.class);
            assertThat(props.getQuery().getCircuitBreakerFailureThreshold()).isEqualTo(5);
            assertThat(props.getQuery().getCircuitBreakerWaitDurationSec()).isEqualTo(30);
            assertThat(props.getQuery().getCircuitBreakerPermittedCallsInHalfOpen()).isEqualTo(2);
        });
    }

    @Test
    void circuitBreakerCustomProperties() {
        contextRunner
                .withPropertyValues(
                        "onec.log.query.circuit-breaker-failure-threshold=10",
                        "onec.log.query.circuit-breaker-wait-duration-sec=60",
                        "onec.log.query.circuit-breaker-permitted-calls-in-half-open=5"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(OnecLogProperties.class);
                    var props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getQuery().getCircuitBreakerFailureThreshold()).isEqualTo(10);
                    assertThat(props.getQuery().getCircuitBreakerWaitDurationSec()).isEqualTo(60);
                    assertThat(props.getQuery().getCircuitBreakerPermittedCallsInHalfOpen()).isEqualTo(5);
                });
    }

    @Test
    void preferPending_fallbackToAvailable() {
        contextRunner
                .withUserConfiguration(ElasticSearchQueryServiceConfig.class)
                .withPropertyValues("onec.log.query.preferred-storage=PENDING")
                .run(context -> {
                    assertThat(context).hasBean("primaryEventLogQueryService");
                    var primary = context.getBean("primaryEventLogQueryService", EventLogQueryService.class);
                    assertThat(primary).isInstanceOf(ElasticSearchEventLogQueryService.class);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class ClickHouseQueryServiceConfig {
        @Bean
        ClickHouseEventLogQueryService clickHouseEventLogQueryService() {
            return mock(ClickHouseEventLogQueryService.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ElasticSearchQueryServiceConfig {
        @Bean
        ElasticSearchEventLogQueryService elasticSearchEventLogQueryService() {
            return mock(ElasticSearchEventLogQueryService.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class OpenSearchQueryServiceConfig {
        @Bean
        OpenSearchEventLogQueryService openSearchEventLogQueryService() {
            return mock(OpenSearchEventLogQueryService.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class AllQueryServicesConfig {
        @Bean
        ClickHouseEventLogQueryService clickHouseEventLogQueryService() {
            return mock(ClickHouseEventLogQueryService.class);
        }

        @Bean
        ElasticSearchEventLogQueryService elasticSearchEventLogQueryService() {
            return mock(ElasticSearchEventLogQueryService.class);
        }

        @Bean
        OpenSearchEventLogQueryService openSearchEventLogQueryService() {
            return mock(OpenSearchEventLogQueryService.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ClickHouseAndElasticSearchConfig {
        @Bean
        ClickHouseEventLogQueryService clickHouseEventLogQueryService() {
            return mock(ClickHouseEventLogQueryService.class);
        }

        @Bean
        ElasticSearchEventLogQueryService elasticSearchEventLogQueryService() {
            return mock(ElasticSearchEventLogQueryService.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ElasticSearchAndOpenSearchConfig {
        @Bean
        ElasticSearchEventLogQueryService elasticSearchEventLogQueryService() {
            return mock(ElasticSearchEventLogQueryService.class);
        }

        @Bean
        OpenSearchEventLogQueryService openSearchEventLogQueryService() {
            return mock(OpenSearchEventLogQueryService.class);
        }
    }
}
