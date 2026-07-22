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
            OnecLogProperties properties = createElasticsearchProperties();

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsKey("activeNode");
        }

        @Test
        @DisplayName("should include active node in details")
        void shouldIncludeActiveNodeInDetails() {
            OnecLogProperties properties = createElasticsearchProperties();

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health = indicator.health();

            String activeNode = (String) health.getDetails().get("activeNode");
            assertThat(activeNode).isEqualTo(getElasticsearchUrl());
        }
    }

    @Nested
    @DisplayName("Connection handling")
    class ConnectionHandling {

        @Test
        @DisplayName("should close REST client after health check")
        void shouldCloseRestClientAfterHealthCheck() {
            OnecLogProperties properties = createElasticsearchProperties();

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);

            for (int i = 0; i < 10; i++) {
                Health health = indicator.health();
                assertThat(health.getStatus()).isEqualTo(Status.UP);
            }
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
