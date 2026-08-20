package com.onec.log.server.health;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import com.onec.log.starter.properties.OnecLogElasticSearchProperties;

@DisplayName("ElasticSearchHealthIndicator")
class ElasticSearchHealthIndicatorTest {

    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        properties = new OnecLogProperties();
        properties.setElasticsearch(new OnecLogElasticSearchProperties());
    }

    @Nested
    @DisplayName("When ElasticSearch has no nodes configured")
    class WhenNoNodes {

        @Test
        @DisplayName("should return DOWN status")
        void shouldReturnDownWhenNoNodes() {
            OnecLogElasticSearchProperties elasticsearch = new OnecLogElasticSearchProperties();
            elasticsearch.setEnabled(true);
            elasticsearch.setNodes(List.of());
            elasticsearch.setUrl(null);
            properties.setElasticsearch(elasticsearch);

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available Elasticsearch connection");
        }

        @Test
        @DisplayName("should return DOWN when nodes list is empty")
        void shouldReturnDownWhenNodesListEmpty() {
            properties.getElasticsearch().setEnabled(true);
            properties.getElasticsearch().setNodes(List.of());
            properties.getElasticsearch().setUrl("");

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("When ElasticSearch node is unreachable")
    class WhenNodeUnreachable {

        @Test
        @DisplayName("should return DOWN status with error details")
        void shouldReturnDownWhenUnreachable() {
            properties.getElasticsearch().setEnabled(true);
            properties.getElasticsearch().setUrl("http://nonexistent-host:9200");

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available Elasticsearch connection");
        }

        @Test
        @DisplayName("should return DOWN with exception details on subsequent health check failures")
        void shouldReturnDownWithExceptionDetails() {
            properties.getElasticsearch().setEnabled(true);
            properties.getElasticsearch().setUrl("http://nonexistent-host:9200");

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health1 = HealthIndicatorTestSupport.refreshedHealth(indicator);
            Health health2 = indicator.health();

            assertThat(health1.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health2.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("Node configuration from URL")
    class NodeConfigurationFromUrl {

        @Test
        @DisplayName("should create node from URL with basic auth")
        void shouldCreateNodeFromUrlWithBasicAuth() {
            properties.getElasticsearch().setEnabled(true);
            properties.getElasticsearch().setUrl("http://localhost:9200");
            properties.getElasticsearch().setUsername("elastic");
            properties.getElasticsearch().setPassword("password");

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }

        @Test
        @DisplayName("should create node from URL without auth")
        void shouldCreateNodeFromUrlWithoutAuth() {
            properties.getElasticsearch().setEnabled(true);
            properties.getElasticsearch().setUrl("http://localhost:9200");
            properties.getElasticsearch().setUsername(null);

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("Multiple nodes configuration")
    class MultipleNodes {

        @Test
        @DisplayName("should try all nodes when first fails")
        void shouldTryAllNodesWhenFirstFails() {
            ElasticSearchNode node1 = new ElasticSearchNode();
            node1.setHost("http://nonexistent1:9200");
            node1.setAuthenticationType(AuthenticationType.NONE);

            ElasticSearchNode node2 = new ElasticSearchNode();
            node2.setHost("http://nonexistent2:9200");
            node2.setAuthenticationType(AuthenticationType.NONE);

            properties.getElasticsearch().setEnabled(true);
            properties.getElasticsearch().setNodes(List.of(node1, node2));

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available Elasticsearch connection");
        }
    }

    @Nested
    @DisplayName("Lifecycle management")
    class LifecycleManagement {

        @Test
        @DisplayName("cleanup should not throw when client is null")
        void cleanupShouldNotThrowWhenClientIsNull() {
            properties.getElasticsearch().setEnabled(true);
            properties.getElasticsearch().setNodes(List.of());
            properties.getElasticsearch().setUrl(null);

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            assertThatCode(indicator::cleanup).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("cleanup should not throw after failed initialization")
        void cleanupShouldNotThrowAfterFailedInit() {
            properties.getElasticsearch().setEnabled(true);
            properties.getElasticsearch().setUrl("http://nonexistent-host:9200");

            ElasticSearchHealthIndicator indicator = new ElasticSearchHealthIndicator(properties);
            assertThatCode(indicator::cleanup).doesNotThrowAnyException();
        }
    }
}
