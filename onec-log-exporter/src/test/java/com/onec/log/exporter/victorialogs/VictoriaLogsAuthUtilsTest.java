package com.onec.log.exporter.victorialogs;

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

class VictoriaLogsAuthUtilsTest {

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
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("BASIC - should add Base64-encoded Authorization header")
        void addAuthentication_basic_correctBase64Header() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.BASIC,
                    null, "admin", "secret", null, null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addAuthentication(builder, node);

            var expected = "Basic " + Base64.getEncoder()
                    .encodeToString("admin:secret".getBytes(StandardCharsets.UTF_8));
            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).hasValue(expected);
        }

        @Test
        @DisplayName("BASIC with null credentials - should encode empty strings")
        void addAuthentication_basicNullCredentials_encodesEmptyStrings() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.BASIC,
                    null, null, null, null, null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addAuthentication(builder, node);

            var expected = "Basic " + Base64.getEncoder()
                    .encodeToString(":".getBytes(StandardCharsets.UTF_8));
            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).hasValue(expected);
        }

        @Test
        @DisplayName("BEARER - should add Bearer token header")
        void addAuthentication_bearer_correctBearerHeader() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.BEARER,
                    "my-token-123", null, null, null, null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).hasValue("Bearer my-token-123");
        }

        @Test
        @DisplayName("BEARER with null token - should not add header")
        void addAuthentication_bearerNullToken_noHeader() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.BEARER,
                    null, null, null, null, null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("BEARER with empty token - should not add header")
        void addAuthentication_bearerEmptyToken_noHeader() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.BEARER,
                    "", null, null, null, null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("null authenticationType - should not add header")
        void addAuthentication_nullAuthType_noHeader() {
            var node = new VictoriaLogsNode();
            node.setHost("http://localhost");
            node.setAuthenticationType(null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addAuthentication(builder, node);

            var header = buildRequest(builder).headers().firstValue("Authorization");
            assertThat(header).isEmpty();
        }

        @Test
        @DisplayName("null builder - should throw NullPointerException")
        void addAuthentication_nullBuilder_throwsNpe() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);

            assertThatNullPointerException()
                    .isThrownBy(() -> VictoriaLogsAuthUtils.addAuthentication(null, node))
                    .withMessageContaining("builder");
        }

        @Test
        @DisplayName("null node - should throw NullPointerException")
        void addAuthentication_nullNode_throwsNpe() {
            var builder = HttpRequest.newBuilder(TEST_URI);

            assertThatNullPointerException()
                    .isThrownBy(() -> VictoriaLogsAuthUtils.addAuthentication(builder, null))
                    .withMessageContaining("node");
        }
    }

    @Nested
    @DisplayName("addTenantHeaders")
    class AddTenantHeaders {

        @Test
        @DisplayName("node accountId and projectId set - should use node values")
        void addTenantHeaders_nodeValues_usesNodeValues() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, "node-account", "node-project");
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addTenantHeaders(builder, node, "global-account", "global-project");

            var request = buildRequest(builder);
            assertThat(request.headers().firstValue("AccountID")).hasValue("node-account");
            assertThat(request.headers().firstValue("ProjectID")).hasValue("node-project");
        }

        @Test
        @DisplayName("node values null, global set - should use global values")
        void addTenantHeaders_nodeNull_usesGlobal() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addTenantHeaders(builder, node, "global-account", "global-project");

            var request = buildRequest(builder);
            assertThat(request.headers().firstValue("AccountID")).hasValue("global-account");
            assertThat(request.headers().firstValue("ProjectID")).hasValue("global-project");
        }

        @Test
        @DisplayName("node values empty, global set - should use global values")
        void addTenantHeaders_nodeEmpty_usesGlobal() {
            var node = new VictoriaLogsNode();
            node.setHost("http://localhost");
            node.setAccountId("");
            node.setProjectId("");
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addTenantHeaders(builder, node, "global-account", "global-project");

            var request = buildRequest(builder);
            assertThat(request.headers().firstValue("AccountID")).hasValue("global-account");
            assertThat(request.headers().firstValue("ProjectID")).hasValue("global-project");
        }

        @Test
        @DisplayName("both values null - should not add headers")
        void addTenantHeaders_bothNull_noHeaders() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addTenantHeaders(builder, node, null, null);

            var request = buildRequest(builder);
            assertThat(request.headers().firstValue("AccountID")).isEmpty();
            assertThat(request.headers().firstValue("ProjectID")).isEmpty();
        }

        @Test
        @DisplayName("both values empty - should not add headers")
        void addTenantHeaders_bothEmpty_noHeaders() {
            var node = new VictoriaLogsNode();
            node.setHost("http://localhost");
            node.setAccountId("");
            node.setProjectId("");
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addTenantHeaders(builder, node, "", "");

            var request = buildRequest(builder);
            assertThat(request.headers().firstValue("AccountID")).isEmpty();
            assertThat(request.headers().firstValue("ProjectID")).isEmpty();
        }

        @Test
        @DisplayName("only accountId set - should add only AccountID header")
        void addTenantHeaders_onlyAccountId_addsOnlyAccountHeader() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, "my-account", null);
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addTenantHeaders(builder, node, null, null);

            var request = buildRequest(builder);
            assertThat(request.headers().firstValue("AccountID")).hasValue("my-account");
            assertThat(request.headers().firstValue("ProjectID")).isEmpty();
        }

        @Test
        @DisplayName("only projectId set - should add only ProjectID header")
        void addTenantHeaders_onlyProjectId_addsOnlyProjectHeader() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, null, "my-project");
            var builder = HttpRequest.newBuilder(TEST_URI);

            VictoriaLogsAuthUtils.addTenantHeaders(builder, node, null, null);

            var request = buildRequest(builder);
            assertThat(request.headers().firstValue("AccountID")).isEmpty();
            assertThat(request.headers().firstValue("ProjectID")).hasValue("my-project");
        }

        @Test
        @DisplayName("null builder - should throw NullPointerException")
        void addTenantHeaders_nullBuilder_throwsNpe() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);

            assertThatNullPointerException()
                    .isThrownBy(() -> VictoriaLogsAuthUtils.addTenantHeaders(null, node, null, null))
                    .withMessageContaining("builder");
        }

        @Test
        @DisplayName("null node - should throw NullPointerException")
        void addTenantHeaders_nullNode_throwsNpe() {
            var builder = HttpRequest.newBuilder(TEST_URI);

            assertThatNullPointerException()
                    .isThrownBy(() -> VictoriaLogsAuthUtils.addTenantHeaders(builder, null, null, null))
                    .withMessageContaining("node");
        }
    }

    @Nested
    @DisplayName("createHttpClient")
    class CreateHttpClient {

        @Test
        @DisplayName("SSL enabled - should create non-null client")
        void createHttpClient_sslEnabled_returnsClient() {
            var node = new VictoriaLogsNode("https://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);

            try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                 var client = VictoriaLogsAuthUtils.createHttpClient(
                         node, Duration.ofSeconds(5), executor)) {
                assertThat(client).isNotNull();
                assertThat(client.connectTimeout()).hasValue(Duration.ofSeconds(5));
            }
        }

        @Test
        @DisplayName("SSL disabled - should create client with insecure SSL context")
        void createHttpClient_sslDisabled_insecureSslContext() throws Exception {
            var node = new VictoriaLogsNode("https://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);
            node.setSslVerificationEnabled(false);

            try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                 var client = VictoriaLogsAuthUtils.createHttpClient(
                         node, Duration.ofSeconds(5), executor)) {
                assertThat(client).isNotNull();
                assertThat(client.sslContext()).isNotEqualTo(SSLContext.getDefault());
            }
        }

        @Test
        @DisplayName("null executor - should create client successfully")
        void createHttpClient_nullExecutor_returnsClient() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);

            try (var client = VictoriaLogsAuthUtils.createHttpClient(node, Duration.ofSeconds(10), null)) {
                assertThat(client).isNotNull();
            }
        }

        @Test
        @DisplayName("null node - should throw NullPointerException")
        void createHttpClient_nullNode_throwsNpe() {
            assertThatNullPointerException()
                    .isThrownBy(() -> VictoriaLogsAuthUtils.createHttpClient(
                            null, Duration.ofSeconds(5), null))
                    .withMessageContaining("node");
        }

        @Test
        @DisplayName("null connectTimeout - should throw NullPointerException")
        void createHttpClient_nullTimeout_throwsNpe() {
            var node = new VictoriaLogsNode("http://localhost", AuthenticationType.NONE,
                    null, null, null, null, null);

            assertThatNullPointerException()
                    .isThrownBy(() -> VictoriaLogsAuthUtils.createHttpClient(node, null, null))
                    .withMessageContaining("connectTimeout");
        }
    }

    @Nested
    @DisplayName("createNodeFromLegacyConfig")
    class CreateNodeFromLegacyConfig {

        @Test
        @DisplayName("bearerToken non-empty - should use BEARER type")
        void createNode_bearerToken_bearerType() {
            var node = VictoriaLogsAuthUtils.createNodeFromLegacyConfig(
                    "http://victorialogs:9428", "user", "pass", "my-token", "acc-1", "proj-1");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
            assertThat(node.getBearerToken()).isEqualTo("my-token");
            assertThat(node.getHost()).isEqualTo("http://victorialogs:9428");
        }

        @Test
        @DisplayName("username non-empty, no bearer - should use BASIC type")
        void createNode_username_basicType() {
            var node = VictoriaLogsAuthUtils.createNodeFromLegacyConfig(
                    "http://victorialogs:9428", "admin", "secret", null, null, null);

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
            assertThat(node.getUserName()).isEqualTo("admin");
            assertThat(node.getPassword()).isEqualTo("secret");
        }

        @Test
        @DisplayName("no credentials - should use NONE type")
        void createNode_noCredentials_noneType() {
            var node = VictoriaLogsAuthUtils.createNodeFromLegacyConfig(
                    "http://victorialogs:9428", null, null, null, null, null);

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.NONE);
        }

        @Test
        @DisplayName("accountId and projectId set - should be present on node")
        void createNode_tenantIdsSet_presentOnNode() {
            var node = VictoriaLogsAuthUtils.createNodeFromLegacyConfig(
                    "http://victorialogs:9428", null, null, null, "my-account", "my-project");

            assertThat(node.getAccountId()).isEqualTo("my-account");
            assertThat(node.getProjectId()).isEqualTo("my-project");
        }

        @Test
        @DisplayName("accountId and projectId null - should not be set on node")
        void createNode_tenantIdsNull_notSet() {
            var node = VictoriaLogsAuthUtils.createNodeFromLegacyConfig(
                    "http://victorialogs:9428", null, null, null, null, null);

            assertThat(node.getAccountId()).isNullOrEmpty();
            assertThat(node.getProjectId()).isNullOrEmpty();
        }

        @Test
        @DisplayName("null url - should throw NullPointerException")
        void createNode_nullUrl_throwsNpe() {
            assertThatNullPointerException()
                    .isThrownBy(() -> VictoriaLogsAuthUtils.createNodeFromLegacyConfig(
                            null, null, null, null, null, null))
                    .withMessageContaining("url");
        }
    }

    @Nested
    @DisplayName("resolveNodes")
    class ResolveNodes {

        @Test
        @DisplayName("nodes non-null non-empty - should return them")
        void resolveNodes_nodesPresent_returnsThem() {
            var existingNode = new VictoriaLogsNode("http://vl-1:9428", AuthenticationType.NONE,
                    null, null, null, null, null);
            var nodes = List.of(existingNode);

            var result = VictoriaLogsAuthUtils.resolveNodes(
                    nodes, "http://fallback:9428", null, null, null, null, null);

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().getHost()).isEqualTo("http://vl-1:9428");
        }

        @Test
        @DisplayName("nodes null, url present - should create single node from legacy config")
        void resolveNodes_nodesNull_createsFromUrl() {
            var result = VictoriaLogsAuthUtils.resolveNodes(
                    null, "http://victorialogs:9428", "admin", "pass", null, "acc-1", "proj-1");

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().getHost()).isEqualTo("http://victorialogs:9428");
            assertThat(result.getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
            assertThat(result.getFirst().getAccountId()).isEqualTo("acc-1");
            assertThat(result.getFirst().getProjectId()).isEqualTo("proj-1");
        }

        @Test
        @DisplayName("nodes empty list, url present - should create single node from legacy config")
        void resolveNodes_nodesEmpty_createsFromUrl() {
            var result = VictoriaLogsAuthUtils.resolveNodes(
                    List.of(), "http://victorialogs:9428", null, null, "token", null, null);

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
        }

        @Test
        @DisplayName("both absent - should return empty list")
        void resolveNodes_bothAbsent_returnsEmpty() {
            var result = VictoriaLogsAuthUtils.resolveNodes(null, null, null, null, null, null, null);

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("nodes null, url blank - should return empty list")
        void resolveNodes_urlBlank_returnsEmpty() {
            var result = VictoriaLogsAuthUtils.resolveNodes(null, "   ", null, null, null, null, null);

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("returned list from nodes is unmodifiable")
        void resolveNodes_nodesPresent_unmodifiableList() {
            var existingNode = new VictoriaLogsNode("http://vl:9428", AuthenticationType.NONE,
                    null, null, null, null, null);

            var result = VictoriaLogsAuthUtils.resolveNodes(
                    List.of(existingNode), null, null, null, null, null, null);

            assertThat(result).isUnmodifiable();
        }

        @Test
        @DisplayName("returned list from legacy config is unmodifiable")
        void resolveNodes_legacyConfig_unmodifiableList() {
            var result = VictoriaLogsAuthUtils.resolveNodes(
                    null, "http://victorialogs:9428", null, null, null, null, null);

            assertThat(result).isUnmodifiable();
        }
    }
}
