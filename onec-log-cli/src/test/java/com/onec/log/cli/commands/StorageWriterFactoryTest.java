package com.onec.log.cli.commands;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.loki.LokiNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("StorageWriterFactory")
class StorageWriterFactoryTest {

    @Nested
    @DisplayName("createClickHouseWriter")
    class CreateClickHouseWriter {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when URL is blank")
        void shouldThrowWhenUrlBlank(String url) {
            assertThatThrownBy(() -> StorageWriterFactory.createClickHouseWriter(url, null, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--ch-url");
        }

        @Test
        @DisplayName("should not throw validation error with valid URL")
        void shouldNotThrowValidationErrorWithValidUrl() {
            try {
                EventLogWriter writer = StorageWriterFactory.createClickHouseWriter(
                        "jdbc:clickhouse://localhost:8123/default", null, null);
                assertThat(writer).isNotNull();
            } catch (ExportCommandException e) {
                throw new AssertionError("Should not throw ExportCommandException for valid URL", e);
            } catch (Exception _) {
                // Connection errors are expected when ClickHouse is not running
            }
        }
    }

    @Nested
    @DisplayName("createElasticSearchWriter")
    class CreateElasticSearchWriter {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when hosts is blank")
        void shouldThrowWhenHostsBlank(String hosts) {
            assertThatThrownBy(() -> StorageWriterFactory.createElasticSearchWriter(
                    hosts, "my-index", null, null, null, false, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--es-hosts");
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when index is blank")
        void shouldThrowWhenIndexBlank(String index) {
            assertThatThrownBy(() -> StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", index, null, null, null, false, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--es-index");
        }

        @ParameterizedTest
        @ValueSource(strings = {" , , ", ",,,"})
        @DisplayName("should throw ExportCommandException when hosts contain only separators/spaces")
        void shouldThrowWhenHostsContainOnlySeparators(String hosts) {
            assertThatThrownBy(() -> StorageWriterFactory.createElasticSearchWriter(
                    hosts, "my-index", null, null, null, false, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("no valid hosts");
        }

        @Test
        @DisplayName("should create writer with valid hosts and index")
        void shouldCreateWriterWithValidParams() {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, null, null, false, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with basic auth")
        void shouldCreateWriterWithBasicAuth() {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, "admin", "secret", false, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with API key auth")
        void shouldCreateWriterWithApiKeyAuth() {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", "id:key", null, null, false, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with deterministic ids enabled")
        void shouldCreateWriterWithDeterministicIds() {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, null, null, false, true, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should propagate refresh interval to storage")
        void shouldPropagateRefreshInterval() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, null, null, false, false, "5m");

            assertThat(readRefreshInterval(writer)).isEqualTo("5m");
        }

        @Test
        @DisplayName("should keep storage default when refresh interval is blank")
        void shouldKeepDefaultWhenRefreshIntervalBlank() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, null, null, false, false, "  ");

            assertThat(readRefreshInterval(writer)).isEqualTo("30s");
        }
    }

    @Nested
    @DisplayName("createOpenSearchWriter")
    class CreateOpenSearchWriter {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when hosts is blank")
        void shouldThrowWhenHostsBlank(String hosts) {
            assertThatThrownBy(() -> StorageWriterFactory.createOpenSearchWriter(
                    hosts, "my-index", null, null, null, false, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--os-hosts");
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when index is blank")
        void shouldThrowWhenIndexBlank(String index) {
            assertThatThrownBy(() -> StorageWriterFactory.createOpenSearchWriter(
                    "https://localhost:9200", index, null, null, null, false, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--os-index");
        }

        @Test
        @DisplayName("should create writer with valid hosts and index")
        void shouldCreateWriterWithValidParams() {
            EventLogWriter writer = StorageWriterFactory.createOpenSearchWriter(
                    "https://localhost:9200", "my-index", null, null, null, false, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with deterministic ids enabled")
        void shouldCreateWriterWithDeterministicIds() {
            EventLogWriter writer = StorageWriterFactory.createOpenSearchWriter(
                    "https://localhost:9200", "my-index", null, null, null, false, true, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should propagate refresh interval to storage")
        void shouldPropagateRefreshInterval() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createOpenSearchWriter(
                    "https://localhost:9200", "my-index", null, null, null, false, false, "10m");

            assertThat(readRefreshInterval(writer)).isEqualTo("10m");
        }
    }

    private static String readRefreshInterval(EventLogWriter storage) throws Exception {
        var field = storage.getClass().getDeclaredField("refreshInterval");
        field.setAccessible(true);
        return (String) field.get(storage);
    }

    @Nested
    @DisplayName("createLogstashWriter")
    class CreateLogstashWriter {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when hosts is blank")
        void shouldThrowWhenHostsBlank(String hosts) {
            assertThatThrownBy(() -> StorageWriterFactory.createLogstashWriter(
                    hosts, null, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--ls-hosts");
        }

        @Test
        @DisplayName("should create writer with valid hosts")
        void shouldCreateWriterWithValidHosts() {
            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", null, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with custom cursor file")
        void shouldCreateWriterWithCustomCursorFile() {
            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", "my-index", false,
                    Path.of("/tmp/test-cursor"));

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("--ls-insecure=true should disable SSL verification on the node (regression: flag was silently ignored)")
        void shouldThreadInsecureFlagToNode() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", null, true, null);

            assertThat(firstLogstashNode(writer).isSslVerificationEnabled()).isFalse();
        }

        @Test
        @DisplayName("insecure=false keeps SSL verification enabled (secure-by-default)")
        void shouldKeepSslVerificationEnabledByDefault() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", null, false, null);

            assertThat(firstLogstashNode(writer).isSslVerificationEnabled()).isTrue();
        }

        private static LogstashNode firstLogstashNode(EventLogWriter writer) throws Exception {
            var field = writer.getClass().getDeclaredField("nodes");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<LogstashNode> nodes = (List<LogstashNode>) field.get(writer);
            return nodes.get(0);
        }
    }

    @Nested
    @DisplayName("createLokiWriter")
    class CreateLokiWriter {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when URL is blank")
        void shouldThrowWhenUrlBlank(String url) {
            assertThatThrownBy(() -> StorageWriterFactory.createLokiWriter(
                    url, null, null, null, null, false, null, false))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--loki-url");
        }

        @Test
        @DisplayName("should create writer with valid URL")
        void shouldCreateWriterWithValidUrl() {
            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "http://localhost:3100", null, null, null, null, false, null, false);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with bearer token auth")
        void shouldCreateWriterWithBearerAuth() {
            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "http://localhost:3100", "my-token", null, null, null, false, null, false);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with basic auth")
        void shouldCreateWriterWithBasicAuth() {
            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "http://localhost:3100", null, "user", "pass", null, false, null, false);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with tenant ID")
        void shouldCreateWriterWithTenantId() {
            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "http://localhost:3100", null, null, null, "my-tenant", false, null, false);

            assertThat(writer).isNotNull();
        }
    }

    @Nested
    @DisplayName("createAlloyWriter")
    class CreateAlloyWriter {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when URL is blank")
        void shouldThrowWhenUrlBlank(String url) {
            assertThatThrownBy(() -> StorageWriterFactory.createAlloyWriter(
                    url, null, null, null, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--alloy-url");
        }

        @Test
        @DisplayName("should create writer with valid URL")
        void shouldCreateWriterWithValidUrl() {
            EventLogWriter writer = StorageWriterFactory.createAlloyWriter(
                    "http://localhost:4318", null, null, null, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with bearer token auth")
        void shouldCreateWriterWithBearerAuth() {
            EventLogWriter writer = StorageWriterFactory.createAlloyWriter(
                    "http://localhost:4318", "my-token", null, null, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with basic auth")
        void shouldCreateWriterWithBasicAuth() {
            EventLogWriter writer = StorageWriterFactory.createAlloyWriter(
                    "http://localhost:4318", null, "user", "pass", false, null);

            assertThat(writer).isNotNull();
        }
    }

    @Nested
    @DisplayName("createVictoriaLogsWriter")
    class CreateVictoriaLogsWriter {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when URL is blank")
        void shouldThrowWhenUrlBlank(String url) {
            var params = new VictoriaLogsWriterParams(
                    url, null, null, null, null, null, false, null,
                    false, null, null, null);
            assertThatThrownBy(() -> StorageWriterFactory.createVictoriaLogsWriter(params))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--vl-url");
        }

        @Test
        @DisplayName("should create writer with valid URL")
        void shouldCreateWriterWithValidUrl() {
            var params = new VictoriaLogsWriterParams(
                    "http://localhost:9428", null, null, null, null, null,
                    false, null, false, null, null, null);
            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with bearer token auth")
        void shouldCreateWriterWithBearerAuth() {
            var params = new VictoriaLogsWriterParams(
                    "http://localhost:9428", "my-token", null, null, null, null,
                    false, null, true, null, null, null);
            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with field mapping")
        void shouldCreateWriterWithFieldMapping() {
            var params = new VictoriaLogsWriterParams(
                    "http://localhost:9428", null, null, null, null, null,
                    false, null, false, "message", "timestamp", "host,app");
            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with custom cursor file")
        void shouldCreateWriterWithCustomCursorFile() {
            var params = new VictoriaLogsWriterParams(
                    "http://localhost:9428", null, null, null, null, null,
                    false, Path.of("/tmp/test-cursor"), false, null, null, null);
            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            assertThat(writer).isNotNull();
        }
    }

    @Nested
    @DisplayName("applyApiKeyAuth")
    class ApplyApiKeyAuth {

        @Test
        @DisplayName("should set NONE auth type")
        void shouldSetNoneAuth() {
            var node = new ElasticSearchNode();
            StorageWriterFactory.applyApiKeyAuth(node, new ResolvedAuth.None(), "Elasticsearch");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.NONE);
        }

        @Test
        @DisplayName("should set BASIC auth with username and password")
        void shouldSetBasicAuth() {
            var node = new ElasticSearchNode();
            StorageWriterFactory.applyApiKeyAuth(node, new ResolvedAuth.Basic("admin", "secret"), "Elasticsearch");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
            assertThat(node.getUserName()).isEqualTo("admin");
            assertThat(node.getPassword()).isEqualTo("secret");
        }

        @Test
        @DisplayName("should set API_KEY auth with id and key")
        void shouldSetApiKeyAuth() {
            var node = new ElasticSearchNode();
            StorageWriterFactory.applyApiKeyAuth(node, new ResolvedAuth.ApiKey("myId", "myKey"), "Elasticsearch");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.API_KEY);
            assertThat(node.getId()).isEqualTo("myId");
            assertThat(node.getApiKey()).isEqualTo("myKey");
        }

        @Test
        @DisplayName("should fall back to NONE when Bearer auth is used on ApiKey-based storage")
        void shouldFallbackToNoneOnBearerAuth() {
            var node = new ElasticSearchNode();
            StorageWriterFactory.applyApiKeyAuth(node, new ResolvedAuth.Bearer("token"), "Elasticsearch");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.NONE);
        }
    }

    @Nested
    @DisplayName("applyBearerAuth")
    class ApplyBearerAuth {

        @Test
        @DisplayName("should set NONE auth type")
        void shouldSetNoneAuth() {
            var node = new LokiNode();
            StorageWriterFactory.applyBearerAuth(node, new ResolvedAuth.None(), "Loki");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.NONE);
        }

        @Test
        @DisplayName("should set BASIC auth with username and password")
        void shouldSetBasicAuth() {
            var node = new LokiNode();
            StorageWriterFactory.applyBearerAuth(node, new ResolvedAuth.Basic("user", "pass"), "Loki");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
            assertThat(node.getUserName()).isEqualTo("user");
            assertThat(node.getPassword()).isEqualTo("pass");
        }

        @Test
        @DisplayName("should set BEARER auth with token")
        void shouldSetBearerAuth() {
            var node = new LokiNode();
            StorageWriterFactory.applyBearerAuth(node, new ResolvedAuth.Bearer("my-token"), "Loki");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
            assertThat(node.getBearerToken()).isEqualTo("my-token");
        }

        @Test
        @DisplayName("should fall back to NONE when API Key auth is used on Bearer-based storage")
        void shouldFallbackToNoneOnApiKeyAuth() {
            var node = new LokiNode();
            StorageWriterFactory.applyBearerAuth(node, new ResolvedAuth.ApiKey("id", "key"), "Loki");

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.NONE);
        }
    }
}
