package com.onec.log.exporter.loki;

import com.onec.log.exporter.auth.AuthenticationType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class LokiAuthUtilsTest {

    private static final URI TEST_URI = URI.create("http://localhost");

    private static HttpRequest buildRequest(HttpRequest.Builder builder) {
        return builder.GET().build();
    }

    @Nested
    @DisplayName("addAuthentication")
    class AddAuthentication {

        @Test
        @DisplayName("NONE - should not add Authorization header")
        void addAuthentication_none_noAuthorizationHeader() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("BASIC - should add Base64-encoded Authorization header")
        void addAuthentication_basic_correctBase64Header() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.BASIC)
                    .userName("admin")
                    .password("secret")
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addAuthentication(builder, node);

            var expected = "Basic " + Base64.getEncoder()
                    .encodeToString("admin:secret".getBytes(StandardCharsets.UTF_8));
            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).hasValue(expected);
        }

        @Test
        @DisplayName("BASIC with null credentials - should encode empty strings")
        void addAuthentication_basicNullCredentials_encodesEmptyStrings() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.BASIC)
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addAuthentication(builder, node);

            var expected = "Basic " + Base64.getEncoder()
                    .encodeToString(":".getBytes(StandardCharsets.UTF_8));
            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).hasValue(expected);
        }

        @Test
        @DisplayName("BEARER - should add Bearer token header")
        void addAuthentication_bearer_correctBearerHeader() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.BEARER)
                    .bearerToken("my-token-123")
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).hasValue("Bearer my-token-123");
        }

        @Test
        @DisplayName("BEARER with null token - should not add header")
        void addAuthentication_bearerNullToken_noHeader() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.BEARER)
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("BEARER with empty token - should not add header")
        void addAuthentication_bearerEmptyToken_noHeader() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.BEARER)
                    .bearerToken("")
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("null authenticationType - should not add header")
        void addAuthentication_nullAuthType_noHeader() {
            var node = new LokiNode();
            node.setHost("http://localhost");
            node.setAuthenticationType(null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("null builder - should throw NullPointerException")
        void addAuthentication_nullBuilder_throwsNpe() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .build();

            assertThatNullPointerException()
                    .isThrownBy(() -> LokiAuthUtils.addAuthentication(null, node))
                    .withMessageContaining("builder");
        }

        @Test
        @DisplayName("null node - should throw NullPointerException")
        void addAuthentication_nullNode_throwsNpe() {
            var builder = HttpRequest.newBuilder(TEST_URI);

            assertThatNullPointerException()
                    .isThrownBy(() -> LokiAuthUtils.addAuthentication(builder, null))
                    .withMessageContaining("node");
        }
    }

    @Nested
    @DisplayName("addTenantHeader")
    class AddTenantHeader {

        @Test
        @DisplayName("node tenantId set - should use node tenantId")
        void addTenantHeader_nodeTenantId_usesNodeValue() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .tenantId("node-tenant")
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addTenantHeader(builder, node, "global-tenant");

            var header = buildRequest(builder).headers().firstValue("X-Scope-OrgID");
            assertThat(header).hasValue("node-tenant");
        }

        @Test
        @DisplayName("node tenantId null, global set - should use global tenantId")
        void addTenantHeader_nodeNull_usesGlobal() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addTenantHeader(builder, node, "global-tenant");

            var header = buildRequest(builder).headers().firstValue("X-Scope-OrgID");
            assertThat(header).hasValue("global-tenant");
        }

        @Test
        @DisplayName("node tenantId empty, global set - should use global tenantId")
        void addTenantHeader_nodeEmpty_usesGlobal() {
            var node = new LokiNode();
            node.setHost("http://localhost");
            node.setTenantId("");
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addTenantHeader(builder, node, "global-tenant");

            var header = buildRequest(builder).headers().firstValue("X-Scope-OrgID");
            assertThat(header).hasValue("global-tenant");
        }

        @Test
        @DisplayName("both tenantIds null - should not add header")
        void addTenantHeader_bothNull_noHeader() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .build();
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addTenantHeader(builder, node, null);

            var header = buildRequest(builder).headers().firstValue("X-Scope-OrgID");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("both tenantIds empty - should not add header")
        void addTenantHeader_bothEmpty_noHeader() {
            var node = new LokiNode();
            node.setHost("http://localhost");
            node.setTenantId("");
            var builder = HttpRequest.newBuilder(TEST_URI);

            LokiAuthUtils.addTenantHeader(builder, node, "");

            var header = buildRequest(builder).headers().firstValue("X-Scope-OrgID");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("null builder - should throw NullPointerException")
        void addTenantHeader_nullBuilder_throwsNpe() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .build();

            assertThatNullPointerException()
                    .isThrownBy(() -> LokiAuthUtils.addTenantHeader(null, node, "tenant"))
                    .withMessageContaining("builder");
        }

        @Test
        @DisplayName("null node - should throw NullPointerException")
        void addTenantHeader_nullNode_throwsNpe() {
            var builder = HttpRequest.newBuilder(TEST_URI);

            assertThatNullPointerException()
                    .isThrownBy(() -> LokiAuthUtils.addTenantHeader(builder, null, "tenant"))
                    .withMessageContaining("node");
        }
    }

    @Nested
    @DisplayName("createHttpClient")
    class CreateHttpClient {

        @Test
        @DisplayName("SSL enabled - should create non-null client")
        void createHttpClient_sslEnabled_returnsClient() {
            var node = LokiNode.builder()
                    .host("https://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .build();

            try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                 var client = LokiAuthUtils.createHttpClient(
                         node, Duration.ofSeconds(5), executor)) {
                assertThat(client).isNotNull();
                assertThat(client.connectTimeout()).hasValue(Duration.ofSeconds(5));
            }
        }

        @Test
        @DisplayName("SSL disabled - should create client with insecure SSL context")
        void createHttpClient_sslDisabled_insecureSslContext() throws Exception {
            var node = LokiNode.builder()
                    .host("https://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .sslVerificationEnabled(false)
                    .connectTimeout(Duration.ofSeconds(5))
                    .responseTimeout(Duration.ofSeconds(10))
                    .build();

            try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                 var client = LokiAuthUtils.createHttpClient(
                         node, Duration.ofSeconds(5), executor)) {
                assertThat(client).isNotNull();
                assertThat(client.sslContext()).isNotEqualTo(SSLContext.getDefault());
            }
        }

        @Test
        @DisplayName("null executor - should create client successfully")
        void createHttpClient_nullExecutor_returnsClient() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .build();

            try (var client = LokiAuthUtils.createHttpClient(node, Duration.ofSeconds(10), null)) {
                assertThat(client).isNotNull();
            }
        }

        @Test
        @DisplayName("null node - should throw NullPointerException")
        void createHttpClient_nullNode_throwsNpe() {
            assertThatNullPointerException()
                    .isThrownBy(() -> LokiAuthUtils.createHttpClient(
                            null, Duration.ofSeconds(5), null))
                    .withMessageContaining("node");
        }

        @Test
        @DisplayName("null connectTimeout - should throw NullPointerException")
        void createHttpClient_nullTimeout_throwsNpe() {
            var node = LokiNode.builder()
                    .host("http://localhost")
                    .authenticationType(AuthenticationType.NONE)
                    .build();

            assertThatNullPointerException()
                    .isThrownBy(() -> LokiAuthUtils.createHttpClient(node, null, null))
                    .withMessageContaining("connectTimeout");
        }
    }

    @Nested
    @DisplayName("createNodeFromLegacyConfig")
    class CreateNodeFromLegacyConfig {

        @Test
        @DisplayName("bearerToken non-empty - should use BEARER type")
        void createNode_bearerToken_bearerType() {
            var node = LokiAuthUtils.createNodeFromLegacyConfig(
                    "http://loki:3100", "user", "pass", "my-token", "tenant-1");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
            assertThat(node.getBearerToken()).isEqualTo("my-token");
            assertThat(node.getHost()).isEqualTo("http://loki:3100");
        }

        @Test
        @DisplayName("username non-empty, no bearer - should use BASIC type")
        void createNode_username_basicType() {
            var node = LokiAuthUtils.createNodeFromLegacyConfig(
                    "http://loki:3100", "admin", "secret", null, null);

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
            assertThat(node.getUserName()).isEqualTo("admin");
            assertThat(node.getPassword()).isEqualTo("secret");
        }

        @Test
        @DisplayName("no credentials - should use NONE type")
        void createNode_noCredentials_noneType() {
            var node = LokiAuthUtils.createNodeFromLegacyConfig(
                    "http://loki:3100", null, null, null, null);

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.NONE);
        }

        @Test
        @DisplayName("tenantId set - should be present on node")
        void createNode_tenantIdSet_presentOnNode() {
            var node = LokiAuthUtils.createNodeFromLegacyConfig(
                    "http://loki:3100", null, null, null, "my-org");

            assertThat(node.getTenantId()).isEqualTo("my-org");
        }

        @Test
        @DisplayName("tenantId null - should not be set on node")
        void createNode_tenantIdNull_notSet() {
            var node = LokiAuthUtils.createNodeFromLegacyConfig(
                    "http://loki:3100", null, null, null, null);

            assertThat(node.getTenantId()).isNullOrEmpty();
        }

        @Test
        @DisplayName("null url - should throw NullPointerException")
        void createNode_nullUrl_throwsNpe() {
            assertThatNullPointerException()
                    .isThrownBy(() -> LokiAuthUtils.createNodeFromLegacyConfig(
                            null, null, null, null, null))
                    .withMessageContaining("url");
        }
    }

    @Nested
    @DisplayName("resolveNodes")
    class ResolveNodes {

        @Test
        @DisplayName("nodes non-null non-empty - should return them")
        void resolveNodes_nodesPresent_returnsThem() {
            var existingNode = LokiNode.builder()
                    .host("http://loki-1:3100")
                    .authenticationType(AuthenticationType.NONE)
                    .build();
            var nodes = List.of(existingNode);

            var result = LokiAuthUtils.resolveNodes(
                    nodes, "http://fallback:3100", null, null, null, null);

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().getHost()).isEqualTo("http://loki-1:3100");
        }

        @Test
        @DisplayName("nodes null, url present - should create single node from legacy config")
        void resolveNodes_nodesNull_createsFromUrl() {
            var result = LokiAuthUtils.resolveNodes(
                    null, "http://loki:3100", "admin", "pass", null, "tenant-1");

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().getHost()).isEqualTo("http://loki:3100");
            assertThat(result.getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
            assertThat(result.getFirst().getTenantId()).isEqualTo("tenant-1");
        }

        @Test
        @DisplayName("nodes empty list, url present - should create single node from legacy config")
        void resolveNodes_nodesEmpty_createsFromUrl() {
            var result = LokiAuthUtils.resolveNodes(
                    List.of(), "http://loki:3100", null, null, "token", null);

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
        }

        @Test
        @DisplayName("both absent - should return empty list")
        void resolveNodes_bothAbsent_returnsEmpty() {
            var result = LokiAuthUtils.resolveNodes(null, null, null, null, null, null);

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("nodes null, url blank - should return empty list")
        void resolveNodes_urlBlank_returnsEmpty() {
            var result = LokiAuthUtils.resolveNodes(null, "   ", null, null, null, null);

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("returned list from nodes is unmodifiable")
        void resolveNodes_nodesPresent_unmodifiableList() {
            var existingNode = LokiNode.builder()
                    .host("http://loki:3100")
                    .authenticationType(AuthenticationType.NONE)
                    .build();

            var result = LokiAuthUtils.resolveNodes(
                    List.of(existingNode), null, null, null, null, null);

            assertThat(result).isUnmodifiable();
        }

        @Test
        @DisplayName("returned list from legacy config is unmodifiable")
        void resolveNodes_legacyConfig_unmodifiableList() {
            var result = LokiAuthUtils.resolveNodes(
                    null, "http://loki:3100", null, null, null, null);

            assertThat(result).isUnmodifiable();
        }
    }
}
