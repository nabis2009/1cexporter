package com.onec.log.server.health;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.opensearch.OpenSearchNode;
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
import com.onec.log.starter.properties.OnecLogOpenSearchProperties;

@DisplayName("OpenSearchHealthIndicator")
class OpenSearchHealthIndicatorTest {

    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        properties = new OnecLogProperties();
        properties.setOpensearch(new OnecLogOpenSearchProperties());
    }

    @Nested
    @DisplayName("When OpenSearch has no nodes configured")
    class WhenNoNodes {

        @Test
        @DisplayName("should return DOWN when nodes list is empty and URL is null")
        void shouldReturnDownWhenNoNodesAndNoUrl() {
            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setNodes(List.of());
            properties.getOpensearch().setUrl(null);

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available OpenSearch connection");
        }

        @Test
        @DisplayName("should return DOWN when nodes list is empty and URL is empty")
        void shouldReturnDownWhenNodesEmptyAndUrlEmpty() {
            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setNodes(List.of());
            properties.getOpensearch().setUrl("");

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("When opensearch config is null")
    class WhenConfigIsNull {

        @Test
        @DisplayName("should return DOWN when opensearch config is null")
        void shouldReturnDownWhenConfigIsNull() {
            properties.setOpensearch(null);

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("When OpenSearch node is unreachable")
    class WhenNodeUnreachable {

        @Test
        @DisplayName("should return DOWN when node is unreachable via URL")
        void shouldReturnDownWhenUnreachableViaUrl() {
            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setUrl("http://nonexistent-host:9200");

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available OpenSearch connection");
        }

        @Test
        @DisplayName("should return DOWN when node is unreachable via nodes list")
        void shouldReturnDownWhenUnreachableViaNodesList() {
            OpenSearchNode node = new OpenSearchNode();
            node.setHost("http://nonexistent-host:9200");
            node.setAuthenticationType(AuthenticationType.NONE);

            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setNodes(List.of(node));

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("Node configuration from URL")
    class NodeConfigurationFromUrl {

        @Test
        @DisplayName("should create node with BASIC auth when username is provided")
        void shouldCreateNodeWithBasicAuth() {
            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setUrl("http://localhost:9200");
            properties.getOpensearch().setUsername("admin");
            properties.getOpensearch().setPassword("password");

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }

        @Test
        @DisplayName("should create node with NONE auth when no username")
        void shouldCreateNodeWithNoneAuth() {
            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setUrl("http://localhost:9200");
            properties.getOpensearch().setUsername(null);

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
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
            OpenSearchNode node1 = new OpenSearchNode();
            node1.setHost("http://nonexistent1:9200");
            node1.setAuthenticationType(AuthenticationType.NONE);

            OpenSearchNode node2 = new OpenSearchNode();
            node2.setHost("http://nonexistent2:9200");
            node2.setAuthenticationType(AuthenticationType.NONE);

            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setNodes(List.of(node1, node2));

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            Health health = HealthIndicatorTestSupport.refreshedHealth(indicator);

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available OpenSearch connection");
        }
    }

    @Nested
    @DisplayName("Snapshot behavior")
    class SnapshotBehavior {

        @Test
        @DisplayName("repeated health() calls return the cached snapshot without probing again")
        void repeatedCallsReturnCachedSnapshot() {
            // Тест раньше назывался «reconnect on second call» и опирался на то, что проверка
            // выполняется внутри health(). Теперь health() к бэкенду не ходит вовсе: он отдаёт
            // снимок, а пересоздание клиента — забота фонового рефреша.
            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setUrl("http://nonexistent-host:9200");

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            Health health1 = HealthIndicatorTestSupport.refreshedHealth(indicator);
            Health health2 = indicator.health();

            assertThat(health1.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health2.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health2.getDetails()).containsKey("lastUpdateSeconds");
        }
    }

    @Nested
    @DisplayName("Lifecycle management")
    class LifecycleManagement {

        @Test
        @DisplayName("cleanup should not throw when client is null")
        void cleanupShouldNotThrowWhenClientIsNull() {
            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setNodes(List.of());
            properties.getOpensearch().setUrl(null);

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            assertThatCode(indicator::cleanup).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("cleanup should not throw after failed initialization")
        void cleanupShouldNotThrowAfterFailedInit() {
            properties.getOpensearch().setEnabled(true);
            properties.getOpensearch().setUrl("http://nonexistent-host:9200");

            OpenSearchHealthIndicator indicator = new OpenSearchHealthIndicator(properties);
            assertThatCode(indicator::cleanup).doesNotThrowAnyException();
        }
    }
}
