package com.onec.log.server.health;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.starter.OnecLogProperties;
import com.onec.log.testkit.AbstractElasticsearchE2ETest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import com.onec.log.starter.properties.OnecLogElasticSearchProperties;

@DisplayName("ElasticSearchHealthIndicator Integration Tests")
class ElasticSearchHealthIndicatorIntegrationTest extends AbstractElasticsearchE2ETest {

    @Nested
    @DisplayName("With running Elasticsearch")
    class WithRunningElasticsearch {

        @Test
        @DisplayName("should return UP status when connection succeeds")
        void shouldReturnUpWhenConnectionSucceeds() {
            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(createElasticsearchProperties());

            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsKey("activeNode");
        }

        @Test
        @DisplayName("should include active node in details")
        void shouldIncludeActiveNodeInDetails() {
            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(createElasticsearchProperties());

            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            String activeNode = (String) health.getDetails().get("activeNode");
            assertThat(activeNode).isEqualTo(getElasticsearchUrl());
        }
    }

    @Nested
    @DisplayName("Connection handling")
    class ConnectionHandling {

        @Test
        @DisplayName("repeated health() calls return the cached snapshot without probing again")
        void repeatedCallsReturnCachedSnapshot() {
            // Тест раньше назывался «should close REST client after health check» и гонял health()
            // десять раз подряд, проверяя, что переиспользование RestClient не ломается. Теперь
            // health() к бэкенду не ходит вовсе: он отдаёт снимок, а RestClient живёт в фоновом
            // рефреше. Проверять здесь осталось то, что повторные чтения снимка стабильны.
            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(createElasticsearchProperties());

            assertThat(HealthIndicatorTestSupport.refreshedHealth(indicator).getStatus()).isEqualTo(Status.UP);

            for (int i = 0; i < 10; i++) {
                Health health = indicator.health();
                assertThat(health.getStatus()).isEqualTo(Status.UP);
                assertThat(health.getDetails()).containsKey("lastUpdateSeconds");
            }
        }

        @Test
        @DisplayName("cleanup closes the REST client and keeps the last snapshot readable")
        void cleanupClosesClientAndKeepsSnapshot() {
            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(createElasticsearchProperties());

            // Именно startedHealth, а не refreshedHealth: тест проверяет сам cleanup(), поэтому
            // индикатор обязан быть живым к моменту вызова.
            HealthIndicatorTestSupport.startedHealth(indicator);
            indicator.cleanup();

            // Закрытие RestClient не должно ронять чтение health: он к бэкенду не обращается,
            // а фоновое обновление уже остановлено.
            assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        }
    }

    private static OnecLogProperties createElasticsearchProperties() {
        ElasticSearchNode node = new ElasticSearchNode(
                getElasticsearchUrl(), AuthenticationType.BASIC, null, null,
                ELASTICSEARCH_TEST_USERNAME, ELASTICSEARCH_TEST_PASSWORD, false);

        OnecLogProperties properties = new OnecLogProperties();
        OnecLogElasticSearchProperties elasticsearch = new OnecLogElasticSearchProperties();
        elasticsearch.setEnabled(true);
        elasticsearch.setNodes(List.of(node));
        properties.setElasticsearch(elasticsearch);
        return properties;
    }
}
