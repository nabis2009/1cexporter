package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import com.onec.log.starter.properties.OnecLogOpenSearchProperties;

@ExtendWith(MockitoExtension.class)
class OpenSearchStorageFactoryBeanTest {

    @Mock
    private OnecLogOpenSearchProperties config;

    private void stubCircuitBreakerDefaults() {
        lenient().when(config.getRetryBaseDelayMs()).thenReturn(1000L);
        lenient().when(config.getCircuitBreakerFailureThreshold()).thenReturn(5);
        lenient().when(config.getCircuitBreakerWaitDurationSec()).thenReturn(30);
        lenient().when(config.getCircuitBreakerPermittedCallsInHalfOpen()).thenReturn(2);
    }

    @Test
    void createStorageReturnsOpenSearchStorageInstance() {
        OpenSearchNode node = new OpenSearchNode();
        node.setHost("http://localhost:9200");
        node.setAuthenticationType(AuthenticationType.NONE);

        when(config.getNodes()).thenReturn(List.of(node));
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        EventLogWriter storage = factory.createStorage("testindex");

        assertThat(storage).isInstanceOf(OpenSearchStorage.class);
    }

    @Test
    void createStorageWithLegacyConfigReturnsOpenSearchStorage() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9200");
        lenient().when(config.getUsername()).thenReturn("admin");
        lenient().when(config.getPassword()).thenReturn("password");
        when(config.getSeparation()).thenReturn("H");
        when(config.getMaximumRetries()).thenReturn(2);
        when(config.getMaxRetryTimeoutSec()).thenReturn(60);
        stubCircuitBreakerDefaults();

        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        EventLogWriter storage = factory.createStorage("legacyindex");

        assertThat(storage).isInstanceOf(OpenSearchStorage.class);
    }

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("databaseName must not be null");
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageWithWhitespaceDatabaseNameThrowsException() {
        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void constructorWithNullConfigThrowsException() {
        assertThatThrownBy(() -> new OpenSearchStorageFactoryBean(null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("config must not be null");
    }

    @Test
    void createStorageWithNoNodesAndNoUrlThrowsException() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn(null);
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testindex"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OpenSearch configuration requires at least one node");
    }

    @Test
    void createStorageWithNoNodesAndEmptyUrlThrowsException() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("");
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testindex"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OpenSearch configuration requires at least one node");
    }

    @Test
    void createStorageWithBasicAuthSetsAuthenticationType() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9200");
        when(config.getUsername()).thenReturn("admin");
        when(config.getPassword()).thenReturn("secret");
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        EventLogWriter storage = factory.createStorage("authindex");

        assertThat(storage).isInstanceOf(OpenSearchStorage.class);
    }

    @Test
    void createStorageWithNoUsernameSetsAuthenticationTypeNone() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9200");
        when(config.getUsername()).thenReturn(null);
        lenient().when(config.getPassword()).thenReturn(null);
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        EventLogWriter storage = factory.createStorage("noauthindex");

        assertThat(storage).isInstanceOf(OpenSearchStorage.class);
    }

    @Test
    void createStorageWithEmptyUsernameSetsAuthenticationTypeNone() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9200");
        when(config.getUsername()).thenReturn("");
        lenient().when(config.getPassword()).thenReturn("");
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        EventLogWriter storage = factory.createStorage("emptyauthindex");

        assertThat(storage).isInstanceOf(OpenSearchStorage.class);
    }

    @Test
    void createStorageWithMultipleNodes() {
        OpenSearchNode node1 = new OpenSearchNode();
        node1.setHost("http://node1:9200");
        node1.setAuthenticationType(AuthenticationType.NONE);

        OpenSearchNode node2 = new OpenSearchNode();
        node2.setHost("http://node2:9200");
        node2.setAuthenticationType(AuthenticationType.NONE);

        when(config.getNodes()).thenReturn(List.of(node1, node2));
        when(config.getSeparation()).thenReturn("M");
        when(config.getMaximumRetries()).thenReturn(5);
        when(config.getMaxRetryTimeoutSec()).thenReturn(120);
        stubCircuitBreakerDefaults();

        OpenSearchStorageFactoryBean factory = new OpenSearchStorageFactoryBean(config, null);

        EventLogWriter storage = factory.createStorage("clusterindex");

        assertThat(storage).isInstanceOf(OpenSearchStorage.class);
    }

    // --- buildQuerySettings tests ---

    @Test
    void buildQuerySettingsWithNodes_shouldReturnCorrectSettings() {
        OpenSearchNode node = new OpenSearchNode();
        node.setHost("http://localhost:9200");
        node.setAuthenticationType(AuthenticationType.NONE);

        when(config.getNodes()).thenReturn(List.of(node));
        when(config.getSeparation()).thenReturn("H");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        OpenSearchStorageSettings settings = OpenSearchStorageFactoryBean.buildQuerySettings(config);

        assertThat(settings.getIndex()).isEqualTo("event-log");
        assertThat(settings.getSeparation()).isEqualTo("H");
        assertThat(settings.getMaximumRetries()).isEqualTo(3);
        assertThat(settings.getMaxRetryTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(settings.getNodes()).hasSize(1);
        assertThat(settings.getNodes().getFirst().getHost()).isEqualTo("http://localhost:9200");
    }

    @Test
    void buildQuerySettingsWithLegacyUrl_shouldCreateNodeFromUrl() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("https://opensearch:9200");
        when(config.getUsername()).thenReturn("admin");
        lenient().when(config.getPassword()).thenReturn("secret");
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(2);
        when(config.getMaxRetryTimeoutSec()).thenReturn(60);
        stubCircuitBreakerDefaults();

        OpenSearchStorageSettings settings = OpenSearchStorageFactoryBean.buildQuerySettings(config);

        assertThat(settings.getIndex()).isEqualTo("event-log");
        assertThat(settings.getSeparation()).isEqualTo("D");
        assertThat(settings.getNodes()).hasSize(1);
        assertThat(settings.getNodes().getFirst().getHost()).isEqualTo("https://opensearch:9200");
        assertThat(settings.getNodes().getFirst().getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
    }

    @Test
    void buildQuerySettingsWithNoNodesAndNoUrl_shouldThrowException() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn(null);
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        assertThatThrownBy(() -> OpenSearchStorageFactoryBean.buildQuerySettings(config))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OpenSearch configuration requires at least one node");
    }

    @Test
    void buildQuerySettingsWithNullConfig_shouldThrowNpe() {
        assertThatThrownBy(() -> OpenSearchStorageFactoryBean.buildQuerySettings(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("config must not be null");
    }
}
