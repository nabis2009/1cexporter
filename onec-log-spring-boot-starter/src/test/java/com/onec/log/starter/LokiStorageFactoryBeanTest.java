package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.loki.CompressionType;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import com.onec.log.starter.properties.OnecLogLokiProperties;

@ExtendWith(MockitoExtension.class)
class LokiStorageFactoryBeanTest {

    @Mock
    private OnecLogLokiProperties config;

    private void stubRetryDefaults() {
        lenient().when(config.getRetryBaseDelayMs()).thenReturn(1000L);
        lenient().when(config.getCursorRetryAttempts()).thenReturn(2);
        lenient().when(config.getCursorRetryDelayMs()).thenReturn(500L);
    }

    private void stubCircuitBreakerDefaults() {
        lenient().when(config.getCircuitBreakerFailureThreshold()).thenReturn(5);
        lenient().when(config.getCircuitBreakerWaitDurationSec()).thenReturn(30);
        lenient().when(config.getCircuitBreakerPermittedCallsInHalfOpen()).thenReturn(2);
    }

    private void stubCursorDefaults() {
        lenient().when(config.getCursorFilePath()).thenReturn(null);
    }

    private void stubConfigDefaults() {
        lenient().when(config.getTenantId()).thenReturn(null);
        lenient().when(config.isGzipEnabled()).thenReturn(true);
        lenient().when(config.isProtobufEnabled()).thenReturn(false);
        lenient().when(config.getMaximumRetries()).thenReturn(3);
        lenient().when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        lenient().when(config.getBatchTimeoutSec()).thenReturn(60);
        stubRetryDefaults();
        stubCircuitBreakerDefaults();
        stubCursorDefaults();
    }

    @Test
    void constructorWithNullConfigThrowsException() {
        assertThatThrownBy(() -> new LokiStorageFactoryBean(null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("config must not be null");
    }

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("databaseName must not be null");
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageWithWhitespaceDatabaseNameThrowsException() {
        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageReturnsLokiStorageInstance() throws Exception {
        stubConfigDefaults();
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithMultipleNodes() throws Exception {
        stubConfigDefaults();
        LokiNode node1 = new LokiNode();
        node1.setHost("http://node1:3100");
        node1.setAuthenticationType(AuthenticationType.NONE);

        LokiNode node2 = new LokiNode();
        node2.setHost("http://node2:3100");
        node2.setAuthenticationType(AuthenticationType.BASIC);
        node2.setUserName("admin");
        node2.setPassword("secret");

        when(config.getNodes()).thenReturn(List.of(node1, node2));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("clusterdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithBearerTokenNode() throws Exception {
        stubConfigDefaults();
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.BEARER);
        node.setBearerToken("grafana-cloud-api-key");
        when(config.getNodes()).thenReturn(List.of(node));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("bearerdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigBearerAuth() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:3100");
        when(config.getBearerToken()).thenReturn("my-api-key");
        lenient().when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("bearerlegacy")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigBasicAuth() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:3100");
        lenient().when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn("exporter");
        lenient().when(config.getPassword()).thenReturn("password");

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("basiclegacy")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigNoCredentials() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:3100");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("noauthdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigEmptyCredentials() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:3100");
        when(config.getBearerToken()).thenReturn("");
        when(config.getUsername()).thenReturn("");
        lenient().when(config.getPassword()).thenReturn("");

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("emptyauthdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void createStorageWithNoNodesAndInvalidUrlThrowsException(String url) {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn(url);

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testdb"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Loki configuration requires at least one node");
    }

    @Test
    void createStorageWithNullNodesAndValidUrlFallsBackToLegacyConfig() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(null);
        when(config.getUrl()).thenReturn("http://localhost:3100");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "/var/lib/1cexporter/cursors"})
    void createStorageWithVariousCursorFilePathValues(String cursorFilePath) throws Exception {
        stubConfigDefaults();
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));
        when(config.getCursorFilePath()).thenReturn(cursorFilePath);

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithGzipDisabled() throws Exception {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(false);
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("nocompressdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithMetrics() throws Exception {
        stubConfigDefaults();
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        ExportMetrics metrics = mock(ExportMetrics.class);
        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, metrics);

        try (EventLogWriter storage = factory.createStorage("metricsdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigTenantId() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:3100");
        when(config.getBearerToken()).thenReturn("api-key");
        when(config.getTenantId()).thenReturn("my-tenant");
        lenient().when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("tenantdb")) {
            assertThat(storage).isInstanceOf(LokiStorage.class);
        }
    }

    // --- buildSettings field-level tests ---

    @Test
    void buildSettingsSetsCorrectDatabaseName() {
        stubConfigDefaults();
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);
        LokiStorageSettings settings = factory.buildSettings("my_database");

        assertThat(settings.getDatabaseName()).isEqualTo("my_database");
    }

    @Test
    void buildSettingsSetsEmptyTenantIdWhenNull() {
        stubConfigDefaults();
        when(config.getTenantId()).thenReturn(null);
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);
        LokiStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getTenantId()).isEmpty();
    }

    @Test
    void buildSettingsSetsConfiguredTenantId() {
        stubConfigDefaults();
        when(config.getTenantId()).thenReturn("my-tenant");
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);
        LokiStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getTenantId()).isEqualTo("my-tenant");
    }

    @Test
    void buildSettingsSetsGzipCompressionWhenEnabled() {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(true);
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);
        LokiStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getCompressionType()).isEqualTo(CompressionType.GZIP);
    }

    @Test
    void buildSettingsSetsNoneCompressionWhenGzipDisabled() {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(false);
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);
        LokiStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getCompressionType()).isEqualTo(CompressionType.NONE);
    }

    @Test
    void buildSettingsPopulatesCorrectNodeCount() {
        stubConfigDefaults();
        LokiNode node1 = new LokiNode();
        node1.setHost("http://node1:3100");
        node1.setAuthenticationType(AuthenticationType.NONE);
        LokiNode node2 = new LokiNode();
        node2.setHost("http://node2:3100");
        node2.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node1, node2));

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);
        LokiStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getNodes()).hasSize(2);
    }

    @Test
    void buildSettingsCreatesSingleNodeFromLegacyUrl() {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:3100");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        LokiStorageFactoryBean factory = new LokiStorageFactoryBean(config, null);
        LokiStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getNodes()).hasSize(1);
        assertThat(settings.getNodes().getFirst().getHost()).isEqualTo("http://localhost:3100");
    }

}
