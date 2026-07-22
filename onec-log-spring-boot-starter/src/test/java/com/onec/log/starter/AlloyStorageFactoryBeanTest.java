package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.alloy.AlloyStorageSettings;
import com.onec.log.exporter.auth.AuthenticationType;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import com.onec.log.starter.properties.OnecLogAlloyProperties;

@ExtendWith(MockitoExtension.class)
class AlloyStorageFactoryBeanTest {

    @Mock
    private OnecLogAlloyProperties config;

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
        lenient().when(config.isGzipEnabled()).thenReturn(true);
        lenient().when(config.getMaximumRetries()).thenReturn(3);
        lenient().when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        lenient().when(config.getBatchTimeoutSec()).thenReturn(60);
        lenient().when(config.getResourceAttributes()).thenReturn(Collections.emptyMap());
        stubRetryDefaults();
        stubCircuitBreakerDefaults();
        stubCursorDefaults();
    }

    @Test
    void constructorWithNullConfigThrowsException() {
        assertThatThrownBy(() -> new AlloyStorageFactoryBean(null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("config must not be null");
    }

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("databaseName must not be null");
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageWithWhitespaceDatabaseNameThrowsException() {
        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageReturnsAlloyStorageInstance() throws Exception {
        stubConfigDefaults();
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithMultipleNodes() throws Exception {
        stubConfigDefaults();
        AlloyNode node1 = new AlloyNode();
        node1.setHost("http://node1:4318");
        node1.setAuthenticationType(AuthenticationType.NONE);

        AlloyNode node2 = new AlloyNode();
        node2.setHost("http://node2:4318");
        node2.setAuthenticationType(AuthenticationType.BASIC);
        node2.setUserName("admin");
        node2.setPassword("secret");

        when(config.getNodes()).thenReturn(List.of(node1, node2));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("clusterdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithBearerTokenNode() throws Exception {
        stubConfigDefaults();
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.BEARER);
        node.setBearerToken("my-api-key");
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("bearerdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigBearerAuth() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:4318");
        when(config.getBearerToken()).thenReturn("my-api-key");
        lenient().when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("bearerlegacy")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigBasicAuth() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:4318");
        lenient().when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn("exporter");
        lenient().when(config.getPassword()).thenReturn("password");

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("basiclegacy")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigNoCredentials() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:4318");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("noauthdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigEmptyCredentials() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:4318");
        when(config.getBearerToken()).thenReturn("");
        when(config.getUsername()).thenReturn("");
        lenient().when(config.getPassword()).thenReturn("");

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("emptyauthdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void createStorageWithNoNodesAndInvalidUrlThrowsException(String url) {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn(url);

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testdb"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Alloy configuration requires at least one node");
    }

    @Test
    void createStorageWithEmptyNodesAndValidUrlFallsBackToLegacyConfig() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:4318");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithExplicitCursorFilePath() throws Exception {
        stubConfigDefaults();
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));
        when(config.getCursorFilePath()).thenReturn("/var/lib/1cexporter/cursors");

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithGzipDisabled() throws Exception {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(false);
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("nocompressdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithMetrics() throws Exception {
        stubConfigDefaults();
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        ExportMetrics metrics = mock(ExportMetrics.class);
        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, metrics);

        try (EventLogWriter storage = factory.createStorage("metricsdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    @Test
    void createStorageWithResourceAttributes() throws Exception {
        stubConfigDefaults();
        when(config.getResourceAttributes()).thenReturn(Map.of(
                "service.name", "1cexporter",
                "deployment.environment", "production"
        ));
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("attrdb")) {
            assertThat(storage).isInstanceOf(AlloyStorage.class);
        }
    }

    // --- buildSettings field-level tests ---

    @Test
    void buildSettingsSetsCorrectDatabaseName() {
        stubConfigDefaults();
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("my_database");

        assertThat(settings.getDatabaseName()).isEqualTo("my_database");
    }

    @Test
    void buildSettingsSetsGzipEnabledFromConfig() {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(true);
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.isGzipEnabled()).isTrue();
    }

    @Test
    void buildSettingsSetsGzipDisabledFromConfig() {
        stubConfigDefaults();
        when(config.isGzipEnabled()).thenReturn(false);
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.isGzipEnabled()).isFalse();
    }

    @Test
    void buildSettingsPopulatesCorrectNodeCount() {
        stubConfigDefaults();
        AlloyNode node1 = new AlloyNode();
        node1.setHost("http://node1:4318");
        node1.setAuthenticationType(AuthenticationType.NONE);
        AlloyNode node2 = new AlloyNode();
        node2.setHost("http://node2:4318");
        node2.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node1, node2));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getNodes()).hasSize(2);
    }

    @Test
    void buildSettingsCreatesSingleNodeFromLegacyUrl() {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:4318");
        when(config.getBearerToken()).thenReturn(null);
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getNodes()).hasSize(1);
        assertThat(settings.getNodes().getFirst().getHost()).isEqualTo("http://localhost:4318");
    }

    @Test
    void buildSettingsPopulatesResourceAttributes() {
        stubConfigDefaults();
        when(config.getResourceAttributes()).thenReturn(Map.of("service.name", "1cexporter"));
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getResourceAttributes()).containsEntry("service.name", "1cexporter");
    }

    @Test
    void buildSettingsWithEmptyResourceAttributesDoesNotFail() {
        stubConfigDefaults();
        when(config.getResourceAttributes()).thenReturn(Collections.emptyMap());
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getResourceAttributes()).isEmpty();
    }

    @Test
    void buildSettingsSetsRetryConfig() {
        stubConfigDefaults();
        when(config.getMaximumRetries()).thenReturn(5);
        when(config.getMaxRetryTimeoutSec()).thenReturn(60);
        when(config.getRetryBaseDelayMs()).thenReturn(2000L);
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getMaximumRetries()).isEqualTo(5);
        assertThat(settings.getMaxRetryTimeout().getSeconds()).isEqualTo(60);
        assertThat(settings.getRetryBaseDelayMs()).isEqualTo(2000L);
    }

    @Test
    void buildSettingsSetsCircuitBreakerConfig() {
        stubConfigDefaults();
        when(config.getCircuitBreakerFailureThreshold()).thenReturn(10);
        when(config.getCircuitBreakerWaitDurationSec()).thenReturn(60);
        when(config.getCircuitBreakerPermittedCallsInHalfOpen()).thenReturn(3);
        AlloyNode node = new AlloyNode();
        node.setHost("http://localhost:4318");
        node.setAuthenticationType(AuthenticationType.NONE);
        when(config.getNodes()).thenReturn(List.of(node));

        AlloyStorageFactoryBean factory = new AlloyStorageFactoryBean(config, null);
        AlloyStorageSettings settings = factory.buildSettings("testdb");

        assertThat(settings.getCircuitBreakerFailureThreshold()).isEqualTo(10);
        assertThat(settings.getCircuitBreakerWaitDurationSec()).isEqualTo(60);
        assertThat(settings.getCircuitBreakerPermittedCallsInHalfOpen()).isEqualTo(3);
    }

}
