package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.file.FileStorage;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorage;
import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.DynamicStorageConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DynamicStorageFactoryTest {

    private ExecutorService executor;
    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        properties = new OnecLogProperties();
    }

    @AfterEach
    void tearDown() {
        executor.close();
    }

    @Test
    void constructorWithNullProviderThrowsException() {
        assertThatThrownBy(() -> new DynamicStorageFactory(null, null, executor, properties))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("provider must not be null");
    }

    @Test
    void constructorWithNullExecutorThrowsException() {
        ActiveStorageProvider provider = Optional::empty;
        assertThatThrownBy(() -> new DynamicStorageFactory(provider, null, null, properties))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("executorService must not be null");
    }

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        ActiveStorageProvider provider = Optional::empty;
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        assertThatThrownBy(() -> factory.createStorage(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("databaseName must not be null");
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        ActiveStorageProvider provider = Optional::empty;
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        assertThatThrownBy(() -> factory.createStorage("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageWithNoActiveConfigThrowsConfigurationException() {
        ActiveStorageProvider provider = Optional::empty;
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        assertThatThrownBy(() -> factory.createStorage("testdb"))
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("No active storage configured");
    }

    @Test
    void createStorageWithUnsupportedTypeThrowsConfigurationException() {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "mongodb", "http://localhost:27017", null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        assertThatThrownBy(() -> factory.createStorage("testdb"))
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("Unsupported storage type: mongodb");
    }

    @Test
    void createClickHouseStorageRoutesToClickHouse() {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "clickhouse", "jdbc:clickhouse://localhost:8123", "default", null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        // ClickHouseClient constructor tries to connect; without a running instance
        // it throws IllegalStateException — confirms correct routing to ClickHouse
        assertThatThrownBy(() -> factory.createStorage("testdb"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to ensure database");
    }

    @Test
    void createElasticSearchStorage() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "elasticsearch", "http://localhost:9200", null, null,
                "H", null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(ElasticSearchStorage.class);
        }
    }

    @Test
    void createElasticSearchStorage_propagatesRefreshInterval() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "elasticsearch", "http://localhost:9200", null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, "5m");
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(readRefreshInterval(storage)).isEqualTo("5m");
        }
    }

    @Test
    void createElasticSearchStorage_blankRefreshIntervalKeepsDefault() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "elasticsearch", "http://localhost:9200", null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, "  ");
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(readRefreshInterval(storage)).isEqualTo("30s");
        }
    }

    @Test
    void createOpenSearchStorage() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "opensearch", "https://localhost:9200", "admin", "admin",
                "D", null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(OpenSearchStorage.class);
        }
    }

    @Test
    void createOpenSearchStorage_propagatesRefreshInterval() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "opensearch", "https://localhost:9200", null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, "10m");
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(readRefreshInterval(storage)).isEqualTo("10m");
        }
    }

    private static String readRefreshInterval(EventLogWriter storage) throws Exception {
        var field = storage.getClass().getDeclaredField("refreshInterval");
        field.setAccessible(true);
        return (String) field.get(storage);
    }

    @Test
    void createLogstashStorage() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "logstash", "localhost:5044", null, null,
                "H", null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(LogstashStorage.class);
        }
    }

    @Test
    void createLokiStorage() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "loki", "http://localhost:3100", null, null,
                null, null, "my-tenant", true, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createAlloyStorage() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "alloy", "http://localhost:4318", null, null,
                null, null, null, true, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createVictoriaLogsStorage() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "victorialogs", "http://localhost:9428", null, null,
                null, null, null, true, null, null, null, null,
                null, "acc1", "proj1", null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createFileStorage() throws Exception {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "file", null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, System.getProperty("java.io.tmpdir"), "json", 100L, true, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(FileStorage.class);
        }
    }

    /**
     * {@code onec.log.file.fsync} is global while every other File knob here comes from
     * {@code storages.json}, so this is the one path where the flag can silently fail to arrive —
     * and it is the path the server uses for operator-defined storages. Asserting on the constructed
     * {@code FileStorage} would not see it: the setting is consumed inside its constructor.
     */
    @Test
    void fileStorageSettingsCarryGlobalFsyncFlag() {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "file", null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, System.getProperty("java.io.tmpdir"), "json", 100L, true, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        assertThat(factory.buildFileSettings(config, "testdb", null).isFsync())
                .as("durable by default")
                .isTrue();

        properties.getFile().setFsync(false);
        assertThat(factory.buildFileSettings(config, "testdb", null).isFsync())
                .as("onec.log.file.fsync=false must reach storages created from storages.json")
                .isFalse();
    }

    @Test
    void createStorageWithStorageIdUsesSpecificConfig() throws Exception {
        DynamicStorageConfig lokiConfig = new DynamicStorageConfig(
                "loki", "http://localhost:3100", null, null,
                null, null, "my-tenant", true, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = new ActiveStorageProvider() {
            @Override
            public Optional<DynamicStorageConfig> getActiveStorageConfig() {
                return Optional.empty();
            }
            @Override
            public Optional<DynamicStorageConfig> getStorageConfig(String storageId) {
                return "loki-1".equals(storageId) ? Optional.of(lokiConfig) : Optional.empty();
            }
        };
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        try (EventLogWriter storage = factory.createStorage("testdb", "loki-1")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithNonexistentStorageIdThrowsConfigurationException() {
        ActiveStorageProvider provider = new ActiveStorageProvider() {
            @Override
            public Optional<DynamicStorageConfig> getActiveStorageConfig() {
                return Optional.empty();
            }
            @Override
            public Optional<DynamicStorageConfig> getStorageConfig(String storageId) {
                return Optional.empty();
            }
        };
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        assertThatThrownBy(() -> factory.createStorage("testdb", "nonexistent"))
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("Storage not found: nonexistent");
    }

    @Test
    void createStorageWithNullStorageIdFallsBackToActiveConfig() {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "clickhouse", "jdbc:clickhouse://localhost:8123", null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        // Falls back to getActiveStorageConfig() → ClickHouse
        assertThatThrownBy(() -> factory.createStorage("testdb", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to ensure database");
    }

    @Test
    void createStorageWithUpperCaseTypeWorks() {
        DynamicStorageConfig config = new DynamicStorageConfig(
                "CLICKHOUSE", "jdbc:clickhouse://localhost:8123", null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        ActiveStorageProvider provider = () -> Optional.of(config);
        DynamicStorageFactory factory = new DynamicStorageFactory(provider, null, executor, properties);

        // Case-insensitive type matching routes to ClickHouse
        assertThatThrownBy(() -> factory.createStorage("testdb"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to ensure database");
    }

    @Nested
    class AppendClickHouseSslParamsTest {

        private static DynamicStorageConfig configWithTruststore(String path, String password) {
            return new DynamicStorageConfig(
                    "clickhouse", "jdbc:clickhouse://localhost:8123", null, null,
                    null, null, null, null, null, null, path, password, null,
                    null, null, null, null, null, null, null, null);
        }

        @Test
        void shouldReturnUnchangedWhenTruststorePathIsNull() {
            String base = "jdbc:clickhouse://localhost:8123;";
            DynamicStorageConfig config = configWithTruststore(null, null);
            assertThat(DynamicStorageFactory.appendClickHouseSslParams(base, config)).isEqualTo(base);
        }

        @Test
        void shouldReturnUnchangedWhenTruststorePathIsBlank() {
            String base = "jdbc:clickhouse://localhost:8123;";
            DynamicStorageConfig config = configWithTruststore("  ", null);
            assertThat(DynamicStorageFactory.appendClickHouseSslParams(base, config)).isEqualTo(base);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/path/to/ca.pem", "/path/to/cert.crt", "/path/to/cert.cer",
                "/path/to/CA.PEM", "/path/to/cert.CRT"})
        void shouldUseSslRootCertForPemFiles(String path) {
            String base = "jdbc:clickhouse:https://host:8443;";
            DynamicStorageConfig config = configWithTruststore(path, null);
            assertThat(DynamicStorageFactory.appendClickHouseSslParams(base, config))
                    .isEqualTo(base + "sslrootcert=" + path + ";");
        }

        @Test
        void shouldUseTrustStoreForJksFile() {
            String base = "jdbc:clickhouse:https://host:8443;";
            DynamicStorageConfig config = configWithTruststore("/path/to/truststore.jks", "changeit");
            String result = DynamicStorageFactory.appendClickHouseSslParams(base, config);
            assertThat(result)
                    .contains("trust_store=/path/to/truststore.jks;")
                    .contains("key_store_type=JKS;")
                    .contains("key_store_password=changeit;");
        }

        @ParameterizedTest
        @ValueSource(strings = {"/path/to/store.p12", "/path/to/store.pfx", "/path/to/STORE.P12"})
        void shouldUsePkcs12TypeForP12AndPfxFiles(String path) {
            String base = "jdbc:clickhouse:https://host:8443;";
            DynamicStorageConfig config = configWithTruststore(path, "pass");
            String result = DynamicStorageFactory.appendClickHouseSslParams(base, config);
            assertThat(result)
                    .contains("trust_store=" + path + ";")
                    .contains("key_store_type=PKCS12;");
        }

        @Test
        void shouldOmitPasswordWhenNull() {
            String base = "jdbc:clickhouse:https://host:8443;";
            DynamicStorageConfig config = configWithTruststore("/path/to/store.jks", null);
            String result = DynamicStorageFactory.appendClickHouseSslParams(base, config);
            assertThat(result)
                    .contains("trust_store=")
                    .doesNotContain("key_store_password=");
        }

        @Test
        void shouldNormalizeWindowsBackslashesInPath() {
            String base = "jdbc:clickhouse:https://host:8443;";
            DynamicStorageConfig config = configWithTruststore("E:\\cert\\certs\\truststore.p12", "changeit");
            String result = DynamicStorageFactory.appendClickHouseSslParams(base, config);
            assertThat(result)
                    .contains("trust_store=E:/cert/certs/truststore.p12;")
                    .contains("key_store_type=PKCS12;")
                    .doesNotContain("\\");
        }

        @Test
        void shouldNormalizeWindowsBackslashesInPemPath() {
            String base = "jdbc:clickhouse:https://host:8443;";
            DynamicStorageConfig config = configWithTruststore("C:\\certs\\ca.pem", null);
            String result = DynamicStorageFactory.appendClickHouseSslParams(base, config);
            assertThat(result)
                    .isEqualTo(base + "sslrootcert=C:/certs/ca.pem;")
                    .doesNotContain("\\");
        }

        @Test
        void shouldEscapeSpecialCharsInPassword() {
            String base = "jdbc:clickhouse:https://host:8443;";
            DynamicStorageConfig config = configWithTruststore("/path/to/store.jks", "p;a=s?s");
            String result = DynamicStorageFactory.appendClickHouseSslParams(base, config);
            assertThat(result).contains("key_store_password=p%3Ba%3Ds%3Fs;");
        }
    }
}
