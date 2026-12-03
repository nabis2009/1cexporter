package com.onec.log.cli.commands;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AbstractStorageNode;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.loki.LokiNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("StorageWriterFactory")
class StorageWriterFactoryTest {

    @TempDir
    Path tempDir;

    private Path createDummyTruststore(String name) throws Exception {
        Path p = tempDir.resolve(name);
        Files.writeString(p, "dummy");
        return p;
    }

    private static AbstractStorageNode firstNode(EventLogWriter writer) throws Exception {
        Class<?> clazz = writer.getClass();
        while (clazz != null) {
            try {
                var field = clazz.getDeclaredField("nodes");
                field.setAccessible(true);
                @SuppressWarnings("unchecked")
                List<AbstractStorageNode> nodes = (List<AbstractStorageNode>) field.get(writer);
                return nodes.get(0);
            } catch (NoSuchFieldException _) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new AssertionError("No 'nodes' field found on " + writer.getClass().getName());
    }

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
                    hosts, "my-index", null, null, null, SslOptions.DEFAULT, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--es-hosts");
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when index is blank")
        void shouldThrowWhenIndexBlank(String index) {
            assertThatThrownBy(() -> StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", index, null, null, null, SslOptions.DEFAULT, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--es-index");
        }

        @ParameterizedTest
        @ValueSource(strings = {" , , ", ",,,"})
        @DisplayName("should throw ExportCommandException when hosts contain only separators/spaces")
        void shouldThrowWhenHostsContainOnlySeparators(String hosts) {
            assertThatThrownBy(() -> StorageWriterFactory.createElasticSearchWriter(
                    hosts, "my-index", null, null, null, SslOptions.DEFAULT, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("no valid hosts");
        }

        @Test
        @DisplayName("should create writer with valid hosts and index")
        void shouldCreateWriterWithValidParams() {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, null, null, SslOptions.DEFAULT, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with basic auth")
        void shouldCreateWriterWithBasicAuth() {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, "admin", "secret", SslOptions.DEFAULT, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with API key auth")
        void shouldCreateWriterWithApiKeyAuth() {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", "id:key", null, null, SslOptions.DEFAULT, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with deterministic ids enabled")
        void shouldCreateWriterWithDeterministicIds() {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, null, null, SslOptions.DEFAULT, true, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should propagate refresh interval to storage")
        void shouldPropagateRefreshInterval() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, null, null, SslOptions.DEFAULT, false, "5m");

            assertThat(readRefreshInterval(writer)).isEqualTo("5m");
        }

        @Test
        @DisplayName("should keep storage default when refresh interval is blank")
        void shouldKeepDefaultWhenRefreshIntervalBlank() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "http://localhost:9200", "my-index", null, null, null, SslOptions.DEFAULT, false, "  ");

            assertThat(readRefreshInterval(writer)).isEqualTo("30s");
        }

        @Test
        @DisplayName("should propagate truststore path and password to ElasticSearch nodes (#156)")
        void shouldPropagateTruststoreToNodes() throws Exception {
            Path ts = createDummyTruststore("es.p12");
            var ssl = new SslOptions(false, ts.toString(), "es-pass");

            EventLogWriter writer = StorageWriterFactory.createElasticSearchWriter(
                    "https://es1:9200,https://es2:9200", "my-index", null, null, null, ssl, false, null);

            AbstractStorageNode node = firstNode(writer);
            assertThat(node.isSslVerificationEnabled()).isTrue();
            assertThat(node.getTruststorePath()).isEqualTo(ts.toString());
            assertThat(node.getTruststorePassword()).isEqualTo("es-pass");
        }

        @Test
        @DisplayName("should reject missing truststore file for ElasticSearch")
        void shouldRejectMissingTruststore() {
            var ssl = new SslOptions(false, tempDir.resolve("missing.p12").toString(), "pass");

            assertThatThrownBy(() -> StorageWriterFactory.createElasticSearchWriter(
                    "https://es1:9200", "my-index", null, null, null, ssl, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("truststore file not found");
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
                    hosts, "my-index", null, null, null, SslOptions.DEFAULT, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--os-hosts");
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should throw ExportCommandException when index is blank")
        void shouldThrowWhenIndexBlank(String index) {
            assertThatThrownBy(() -> StorageWriterFactory.createOpenSearchWriter(
                    "https://localhost:9200", index, null, null, null, SslOptions.DEFAULT, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--os-index");
        }

        @Test
        @DisplayName("should create writer with valid hosts and index")
        void shouldCreateWriterWithValidParams() {
            EventLogWriter writer = StorageWriterFactory.createOpenSearchWriter(
                    "https://localhost:9200", "my-index", null, null, null, SslOptions.DEFAULT, false, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with deterministic ids enabled")
        void shouldCreateWriterWithDeterministicIds() {
            EventLogWriter writer = StorageWriterFactory.createOpenSearchWriter(
                    "https://localhost:9200", "my-index", null, null, null, SslOptions.DEFAULT, true, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should propagate refresh interval to storage")
        void shouldPropagateRefreshInterval() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createOpenSearchWriter(
                    "https://localhost:9200", "my-index", null, null, null, SslOptions.DEFAULT, false, "10m");

            assertThat(readRefreshInterval(writer)).isEqualTo("10m");
        }

        @Test
        @DisplayName("should propagate truststore path and password to OpenSearch nodes (#156)")
        void shouldPropagateTruststoreToNodes() throws Exception {
            Path ts = createDummyTruststore("os.jks");
            var ssl = new SslOptions(false, ts.toString(), "os-pass");

            EventLogWriter writer = StorageWriterFactory.createOpenSearchWriter(
                    "https://os1:9200", "my-index", null, null, null, ssl, false, null);

            AbstractStorageNode node = firstNode(writer);
            assertThat(node.isSslVerificationEnabled()).isTrue();
            assertThat(node.getTruststorePath()).isEqualTo(ts.toString());
            assertThat(node.getTruststorePassword()).isEqualTo("os-pass");
        }

        @Test
        @DisplayName("should reject missing truststore file for OpenSearch")
        void shouldRejectMissingTruststore() {
            var ssl = new SslOptions(false, tempDir.resolve("missing.jks").toString(), null);

            assertThatThrownBy(() -> StorageWriterFactory.createOpenSearchWriter(
                    "https://os1:9200", "my-index", null, null, null, ssl, false, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("truststore file not found");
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
                    hosts, null, SslOptions.DEFAULT, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--ls-hosts");
        }

        @Test
        @DisplayName("should create writer with valid hosts")
        void shouldCreateWriterWithValidHosts() {
            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", null, SslOptions.DEFAULT, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with custom cursor file")
        void shouldCreateWriterWithCustomCursorFile() {
            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", "my-index", SslOptions.DEFAULT,
                    Path.of("/tmp/test-cursor"));

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("--ls-insecure=true should disable SSL verification on the node (regression: flag was silently ignored)")
        void shouldThreadInsecureFlagToNode() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", null, SslOptions.insecureOnly(true), null);

            assertThat(firstNode(writer).isSslVerificationEnabled()).isFalse();
        }

        @Test
        @DisplayName("insecure=false keeps SSL verification enabled (secure-by-default)")
        void shouldKeepSslVerificationEnabledByDefault() throws Exception {
            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", null, SslOptions.DEFAULT, null);

            assertThat(firstNode(writer).isSslVerificationEnabled()).isTrue();
        }

        @Test
        @DisplayName("should propagate truststore path and password to Logstash nodes (#156)")
        void shouldPropagateTruststoreToNodes() throws Exception {
            Path ts = createDummyTruststore("ls.pem");
            var ssl = new SslOptions(false, ts.toString(), "ls-pass");

            EventLogWriter writer = StorageWriterFactory.createLogstashWriter(
                    "localhost:5044", null, ssl, null);

            AbstractStorageNode node = firstNode(writer);
            assertThat(node.isSslVerificationEnabled()).isTrue();
            assertThat(node.getTruststorePath()).isEqualTo(ts.toString());
            assertThat(node.getTruststorePassword()).isEqualTo("ls-pass");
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
                    url, null, null, null, null, SslOptions.DEFAULT, null, false))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--loki-url");
        }

        @Test
        @DisplayName("should create writer with valid URL")
        void shouldCreateWriterWithValidUrl() {
            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "http://localhost:3100", null, null, null, null, SslOptions.DEFAULT, null, false);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with bearer token auth")
        void shouldCreateWriterWithBearerAuth() {
            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "http://localhost:3100", "my-token", null, null, null, SslOptions.DEFAULT, null, false);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with basic auth")
        void shouldCreateWriterWithBasicAuth() {
            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "http://localhost:3100", null, "user", "pass", null, SslOptions.DEFAULT, null, false);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with tenant ID")
        void shouldCreateWriterWithTenantId() {
            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "http://localhost:3100", null, null, null, "my-tenant", SslOptions.DEFAULT, null, false);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should propagate truststore path and password to Loki node (#156)")
        void shouldPropagateTruststoreToNode() throws Exception {
            Path ts = createDummyTruststore("loki.p12");
            var ssl = new SslOptions(false, ts.toString(), "loki-pass");

            EventLogWriter writer = StorageWriterFactory.createLokiWriter(
                    "https://loki:3100", null, null, null, null, ssl, null, false);

            AbstractStorageNode node = firstNode(writer);
            assertThat(node.isSslVerificationEnabled()).isTrue();
            assertThat(node.getTruststorePath()).isEqualTo(ts.toString());
            assertThat(node.getTruststorePassword()).isEqualTo("loki-pass");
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
                    url, null, null, null, SslOptions.DEFAULT, null))
                    .isInstanceOf(ExportCommandException.class)
                    .hasMessageContaining("--alloy-url");
        }

        @Test
        @DisplayName("should create writer with valid URL")
        void shouldCreateWriterWithValidUrl() {
            EventLogWriter writer = StorageWriterFactory.createAlloyWriter(
                    "http://localhost:4318", null, null, null, SslOptions.DEFAULT, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with bearer token auth")
        void shouldCreateWriterWithBearerAuth() {
            EventLogWriter writer = StorageWriterFactory.createAlloyWriter(
                    "http://localhost:4318", "my-token", null, null, SslOptions.DEFAULT, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with basic auth")
        void shouldCreateWriterWithBasicAuth() {
            EventLogWriter writer = StorageWriterFactory.createAlloyWriter(
                    "http://localhost:4318", null, "user", "pass", SslOptions.DEFAULT, null);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should propagate truststore path and password to Alloy node (#156)")
        void shouldPropagateTruststoreToNode() throws Exception {
            Path ts = createDummyTruststore("alloy.pem");
            var ssl = new SslOptions(false, ts.toString(), "alloy-pass");

            EventLogWriter writer = StorageWriterFactory.createAlloyWriter(
                    "https://alloy:4318", null, null, null, ssl, null);

            AbstractStorageNode node = firstNode(writer);
            assertThat(node.isSslVerificationEnabled()).isTrue();
            assertThat(node.getTruststorePath()).isEqualTo(ts.toString());
            assertThat(node.getTruststorePassword()).isEqualTo("alloy-pass");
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
                    url, null, null, null, null, null, SslOptions.DEFAULT, null,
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
                    SslOptions.DEFAULT, null, false, null, null, null);
            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with bearer token auth")
        void shouldCreateWriterWithBearerAuth() {
            var params = new VictoriaLogsWriterParams(
                    "http://localhost:9428", "my-token", null, null, null, null,
                    SslOptions.DEFAULT, null, true, null, null, null);
            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with field mapping")
        void shouldCreateWriterWithFieldMapping() {
            var params = new VictoriaLogsWriterParams(
                    "http://localhost:9428", null, null, null, null, null,
                    SslOptions.DEFAULT, null, false, "message", "timestamp", "host,app");
            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should create writer with custom cursor file")
        void shouldCreateWriterWithCustomCursorFile() {
            var params = new VictoriaLogsWriterParams(
                    "http://localhost:9428", null, null, null, null, null,
                    SslOptions.DEFAULT, Path.of("/tmp/test-cursor"), false, null, null, null);
            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            assertThat(writer).isNotNull();
        }

        @Test
        @DisplayName("should propagate truststore path and password to VictoriaLogs node (#156)")
        void shouldPropagateTruststoreToNode() throws Exception {
            Path ts = createDummyTruststore("vl.jks");
            var params = new VictoriaLogsWriterParams(
                    "https://vl:9428", null, null, null, null, null,
                    new SslOptions(false, ts.toString(), "vl-pass"), null, false, null, null, null);

            EventLogWriter writer = StorageWriterFactory.createVictoriaLogsWriter(params);

            AbstractStorageNode node = firstNode(writer);
            assertThat(node.isSslVerificationEnabled()).isTrue();
            assertThat(node.getTruststorePath()).isEqualTo(ts.toString());
            assertThat(node.getTruststorePassword()).isEqualTo("vl-pass");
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
