package com.onec.log.server.health;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import com.onec.log.starter.properties.OnecLogLokiProperties;

@DisplayName("LokiHealthIndicator")
class LokiHealthIndicatorTest {

    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        properties = new OnecLogProperties();
        properties.setLoki(new OnecLogLokiProperties());
    }

    @Nested
    @DisplayName("When Loki is disabled")
    class WhenDisabled {

        @Test
        @DisplayName("should return UNKNOWN status when Loki is not enabled")
        void shouldReturnUnknownWhenLokiDisabled() {
            properties.getLoki().setEnabled(false);

            var indicator = new LokiHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
            assertThat(health.getDetails()).containsEntry("message", "Loki storage is not enabled");
        }

        @Test
        @DisplayName("should return UNKNOWN when Loki config is null")
        void shouldReturnUnknownWhenConfigIsNull() {
            properties.setLoki(null);

            var indicator = new LokiHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        }
    }

    @Nested
    @DisplayName("When no nodes configured")
    class WhenNoNodes {

        @Test
        @DisplayName("should return DOWN when no nodes and no URL configured")
        void shouldReturnDownWhenNoNodesConfigured() {
            OnecLogLokiProperties loki = new OnecLogLokiProperties();
            loki.setEnabled(true);
            loki.setNodes(List.of());
            loki.setUrl(null);
            properties.setLoki(loki);

            var indicator = new LokiHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available Loki nodes");
        }

        @Test
        @DisplayName("should return DOWN when nodes list is empty and URL is empty")
        void shouldReturnDownWhenNodesListEmptyAndUrlEmpty() {
            properties.getLoki().setEnabled(true);
            properties.getLoki().setNodes(List.of());
            properties.getLoki().setUrl("");

            var indicator = new LokiHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("When Loki node is unreachable")
    class WhenNodeUnreachable {

        @Test
        @DisplayName("should return DOWN when node is unreachable via URL config")
        void shouldReturnDownWhenUnreachableViaUrl() {
            properties.getLoki().setEnabled(true);
            properties.getLoki().setUrl("http://nonexistent-loki-host:3100");

            var indicator = new LokiHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available Loki nodes");
        }

        @Test
        @DisplayName("should return DOWN when node is unreachable via nodes list config")
        void shouldReturnDownWhenUnreachableViaNodesList() {
            LokiNode node = new LokiNode();
            node.setHost("http://nonexistent-loki-host:3100");
            node.setAuthenticationType(AuthenticationType.NONE);

            properties.getLoki().setEnabled(true);
            properties.getLoki().setNodes(List.of(node));

            var indicator = new LokiHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available Loki nodes");
        }
    }

    @Nested
    @DisplayName("Node resolution from legacy URL config")
    class NodeResolutionFromUrl {

        @Test
        @DisplayName("should resolve node with NONE auth when no credentials provided")
        void shouldResolveNodeWithNoneAuth() {
            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setUrl("http://localhost:3100");
            config.setUsername(null);
            config.setPassword(null);
            config.setBearerToken(null);

            List<LokiNode> nodes = LokiHealthIndicator.resolveNodes(config);

            assertThat(nodes).hasSize(1);
            assertThat(nodes.getFirst().getHost()).isEqualTo("http://localhost:3100");
            assertThat(nodes.getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.NONE);
        }

        @Test
        @DisplayName("should resolve node with BASIC auth when username is provided")
        void shouldResolveNodeWithBasicAuth() {
            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setUrl("http://localhost:3100");
            config.setUsername("admin");
            config.setPassword("secret");

            List<LokiNode> nodes = LokiHealthIndicator.resolveNodes(config);

            assertThat(nodes).hasSize(1);
            assertThat(nodes.getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
            assertThat(nodes.getFirst().getUserName()).isEqualTo("admin");
            assertThat(nodes.getFirst().getPassword()).isEqualTo("secret");
        }

        @Test
        @DisplayName("should resolve node with BEARER auth when bearerToken is provided")
        void shouldResolveNodeWithBearerAuth() {
            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setUrl("http://localhost:3100");
            config.setBearerToken("my-grafana-cloud-token");

            List<LokiNode> nodes = LokiHealthIndicator.resolveNodes(config);

            assertThat(nodes).hasSize(1);
            assertThat(nodes.getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
            assertThat(nodes.getFirst().getBearerToken()).isEqualTo("my-grafana-cloud-token");
        }

        @Test
        @DisplayName("should prefer BEARER over BASIC when both are provided")
        void shouldPreferBearerOverBasic() {
            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setUrl("http://localhost:3100");
            config.setUsername("admin");
            config.setPassword("secret");
            config.setBearerToken("my-token");

            List<LokiNode> nodes = LokiHealthIndicator.resolveNodes(config);

            assertThat(nodes).hasSize(1);
            assertThat(nodes.getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
            assertThat(nodes.getFirst().getBearerToken()).isEqualTo("my-token");
        }

        @Test
        @DisplayName("should return empty list when config is null")
        void shouldReturnEmptyWhenConfigIsNull() {
            List<LokiNode> nodes = LokiHealthIndicator.resolveNodes(null);

            assertThat(nodes).isEmpty();
        }

        @Test
        @DisplayName("should return empty list when neither nodes nor URL configured")
        void shouldReturnEmptyWhenNoNodesAndNoUrl() {
            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setNodes(List.of());
            config.setUrl(null);

            List<LokiNode> nodes = LokiHealthIndicator.resolveNodes(config);

            assertThat(nodes).isEmpty();
        }

        @Test
        @DisplayName("should use explicit nodes when configured")
        void shouldUseExplicitNodesWhenConfigured() {
            LokiNode node = new LokiNode();
            node.setHost("http://loki-node1:3100");
            node.setAuthenticationType(AuthenticationType.BASIC);

            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setNodes(List.of(node));
            config.setUrl("http://legacy-url:3100");

            List<LokiNode> nodes = LokiHealthIndicator.resolveNodes(config);

            assertThat(nodes).hasSize(1);
            assertThat(nodes.getFirst().getHost()).isEqualTo("http://loki-node1:3100");
        }

        @Test
        @DisplayName("should set tenantId on resolved node")
        void shouldSetTenantIdOnResolvedNode() {
            OnecLogLokiProperties config = new OnecLogLokiProperties();
            config.setUrl("http://localhost:3100");
            config.setTenantId("my-tenant");

            List<LokiNode> nodes = LokiHealthIndicator.resolveNodes(config);

            assertThat(nodes).hasSize(1);
            assertThat(nodes.getFirst().getTenantId()).isEqualTo("my-tenant");
        }
    }

    @Nested
    @DisplayName("Multiple nodes configuration")
    class MultipleNodes {

        @Test
        @DisplayName("should try all nodes when first fails")
        void shouldTryAllNodesWhenFirstFails() {
            LokiNode node1 = new LokiNode();
            node1.setHost("http://nonexistent1:3100");
            node1.setAuthenticationType(AuthenticationType.NONE);

            LokiNode node2 = new LokiNode();
            node2.setHost("http://nonexistent2:3100");
            node2.setAuthenticationType(AuthenticationType.NONE);

            properties.getLoki().setEnabled(true);
            properties.getLoki().setNodes(List.of(node1, node2));

            var indicator = new LokiHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
            assertThat(health.getDetails()).containsEntry("error", "No available Loki nodes");
        }
    }

    @Nested
    @DisplayName("Nodes list takes priority over legacy URL")
    class NodesPriority {

        @Test
        @DisplayName("should use nodes list when both nodes and URL are configured")
        void shouldPreferNodesListOverUrl() {
            LokiNode node = new LokiNode();
            node.setHost("http://nonexistent-node:3100");
            node.setAuthenticationType(AuthenticationType.NONE);

            properties.getLoki().setEnabled(true);
            properties.getLoki().setUrl("http://nonexistent-url:3100");
            properties.getLoki().setNodes(List.of(node));

            var indicator = new LokiHealthIndicator(properties);
            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("When initialization is interrupted")
    class WhenInterrupted {

        /**
         * Regression: a probe interrupted mid-connect must not leave the indicator in a
         * falsely-initialized state. {@code tryConnectNode} now returns {@code false} (not
         * {@code true}) on {@code InterruptedException}, and {@code initializeClient} stops
         * probing once the interrupt flag is set — so no further node is contacted, the active
         * client stays unset and {@code health()} reports DOWN while preserving the interrupt.
         */
        @Test
        @DisplayName("should report DOWN, stop after the first node, and preserve the interrupt flag")
        void shouldReportDownAndStopProbingWhenInterrupted() {
            LokiNode node1 = new LokiNode();
            node1.setHost("http://nonexistent1:3100");
            node1.setAuthenticationType(AuthenticationType.NONE);
            LokiNode node2 = new LokiNode();
            node2.setHost("http://nonexistent2:3100");
            node2.setAuthenticationType(AuthenticationType.NONE);

            // Build while disabled so the constructor's eager init is a no-op (the overridable
            // createNodeHttpClient must not run before this subclass's fields are initialized).
            properties.getLoki().setEnabled(false);
            var indicator = new InterruptOnSendLokiHealthIndicator(properties);
            properties.getLoki().setNodes(List.of(node1, node2));
            properties.getLoki().setEnabled(true);

            try {
                Health health = indicator.health();

                assertThat(health.getStatus()).isEqualTo(Status.DOWN);
                assertThat(health.getDetails()).containsEntry("error", "No available Loki nodes");
                // Interrupt short-circuits the loop: only the first node is contacted.
                assertThat(indicator.clientCreations.get()).isEqualTo(1);
                // The interrupt status is propagated to the caller, not swallowed.
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                // Clear the interrupt so it does not leak into sibling tests.
                Thread.interrupted();
            }
        }
    }

    /** Loki indicator whose HTTP client always throws {@link InterruptedException} from {@code send}. */
    private static final class InterruptOnSendLokiHealthIndicator extends LokiHealthIndicator {
        private final java.util.concurrent.atomic.AtomicInteger clientCreations =
                new java.util.concurrent.atomic.AtomicInteger();

        InterruptOnSendLokiHealthIndicator(OnecLogProperties properties) {
            super(properties);
        }

        @Override
        protected java.net.http.HttpClient createNodeHttpClient(LokiNode node,
                java.time.Duration connectTimeout, java.util.concurrent.ExecutorService executor) {
            clientCreations.incrementAndGet();
            java.net.http.HttpClient client = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
            try {
                org.mockito.Mockito.when(client.send(org.mockito.ArgumentMatchers.any(),
                                org.mockito.ArgumentMatchers.<java.net.http.HttpResponse.BodyHandler<String>>any()))
                        .thenThrow(new InterruptedException("simulated interrupt during health probe"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return client;
        }
    }
}
