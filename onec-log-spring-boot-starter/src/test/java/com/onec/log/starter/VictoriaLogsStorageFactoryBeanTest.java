package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorage;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorageSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import com.onec.log.starter.properties.OnecLogVictoriaLogsProperties;

@ExtendWith(MockitoExtension.class)
class VictoriaLogsStorageFactoryBeanTest {

    @Mock
    private OnecLogVictoriaLogsProperties config;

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
        lenient().when(config.getAccountId()).thenReturn(null);
        lenient().when(config.getProjectId()).thenReturn(null);
        lenient().when(config.isGzipEnabled()).thenReturn(true);
        lenient().when(config.getMaximumRetries()).thenReturn(3);
        lenient().when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        lenient().when(config.getBatchTimeoutSec()).thenReturn(60);
        stubRetryDefaults();
        stubCircuitBreakerDefaults();
        stubCursorDefaults();
    }

    @Test
    void constructorWithNullConfigThrowsException() {
        assertThatThrownBy(() -> new VictoriaLogsStorageFactoryBean(null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("config must not be null");
    }

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("databaseName must not be null");
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageWithWhitespaceDatabaseNameThrowsException() {
        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageReturnsVictoriaLogsStorageInstance() throws Exception {
        stubConfigDefaults();
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithMultipleNodes() throws Exception {
        stubConfigDefaults();
        VictoriaLogsNode node1 = new VictoriaLogsNode();
        node1.setHost("http://node1:9428");
        node1.setAuthenticationType(AuthenticationType.NONE);

        VictoriaLogsNode node2 = new VictoriaLogsNode();
        node2.setHost("http://node2:9428");
        node2.setAuthenticationType(AuthenticationType.BASIC);
        node2.setUserName("admin");
        node2.setPassword("secret");

        when(config.getNodes()).thenReturn(List.of(node1, node2));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("clusterdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithBearerTokenNode() throws Exception {
        stubConfigDefaults();
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.BEARER);
        node.setBearerToken("my-api-key");
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("bearerdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigBearerAuth() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9428");
        when(config.getBearerToken()).thenReturn("my-api-key");
        lenient().when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("bearerlegacy")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigBasicAuth() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9428");
        lenient().when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn("exporter");
        lenient().when(config.getPassword()).thenReturn("password");

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("basiclegacy")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigNoCredentials() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9428");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("noauthdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithNoNodesAndNoUrlThrowsException() {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn(null);

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testdb"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("VictoriaLogs configuration requires at least one node");
    }

    @Test
    void createStorageWithNoNodesAndEmptyUrlThrowsException() {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("");

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testdb"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("VictoriaLogs configuration requires at least one node");
    }

    @Test
    void createStorageWithNullNodesAndValidUrlFallsBackToLegacyConfig() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(null);
        when(config.getUrl()).thenReturn("http://localhost:9428");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithExplicitCursorFilePath() throws Exception {
        stubConfigDefaults();
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));
        when(config.getCursorFilePath()).thenReturn("/var/lib/1cexporter/cursors");

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithGzipDisabled() throws Exception {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(false);
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("nocompressdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithMetrics() throws Exception {
        stubConfigDefaults();
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        ExportMetrics metrics = mock(ExportMetrics.class);
        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, metrics);

        try (EventLogWriter storage = factory.createStorage("metricsdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    @Test
    void createStorageWithAccountIdAndProjectId() throws Exception {
        stubConfigDefaults();
        when(config.getAccountId()).thenReturn("42");
        when(config.getProjectId()).thenReturn("7");
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("tenantdb")) {
            assertThat(storage).isInstanceOf(VictoriaLogsStorage.class);
        }
    }

    // --- buildSettings field-level tests ---

    @Test
    void buildSettingsSetsCorrectDatabaseName() {
        stubConfigDefaults();
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);
        VictoriaLogsStorageSettings settings = factory.buildSettings("my_database");

        assertThat(settings.getDatabaseName()).isEqualTo("my_database");
    }

    @Test
    void buildSettingsSetsEmptyAccountIdWhenNull() {
        stubConfigDefaults();
        when(config.getAccountId()).thenReturn(null);
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);
        VictoriaLogsStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getAccountId()).isEmpty();
    }

    @Test
    void buildSettingsSetsConfiguredAccountId() {
        stubConfigDefaults();
        when(config.getAccountId()).thenReturn("42");
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);
        VictoriaLogsStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getAccountId()).isEqualTo("42");
    }

    @Test
    void buildSettingsSetsGzipEnabled() {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(true);
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);
        VictoriaLogsStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.isGzipEnabled()).isTrue();
    }

    @Test
    void buildSettingsSetsGzipDisabled() {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(false);
        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost("http://localhost:9428");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);
        VictoriaLogsStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.isGzipEnabled()).isFalse();
    }

    @Test
    void buildSettingsPopulatesCorrectNodeCount() {
        stubConfigDefaults();
        VictoriaLogsNode node1 = new VictoriaLogsNode();
        node1.setHost("http://node1:9428");
        node1.setAuthenticationType(AuthenticationType.NONE);
        VictoriaLogsNode node2 = new VictoriaLogsNode();
        node2.setHost("http://node2:9428");
        node2.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node1, node2));

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);
        VictoriaLogsStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getNodes()).hasSize(2);
    }

    @Test
    void buildSettingsCreatesSingleNodeFromLegacyUrl() {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9428");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        VictoriaLogsStorageFactoryBean factory = new VictoriaLogsStorageFactoryBean(config, null);
        VictoriaLogsStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getNodes()).hasSize(1);
        assertThat(settings.getNodes().getFirst().getHost()).isEqualTo("http://localhost:9428");
    }
}
