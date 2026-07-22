package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import com.onec.log.starter.properties.OnecLogElasticSearchProperties;

@ExtendWith(MockitoExtension.class)
class ElasticSearchStorageFactoryBeanTest {

    @Mock
    private OnecLogElasticSearchProperties config;

    private void stubCircuitBreakerDefaults() {
        lenient().when(config.getRetryBaseDelayMs()).thenReturn(1000L);
        lenient().when(config.getCircuitBreakerFailureThreshold()).thenReturn(5);
        lenient().when(config.getCircuitBreakerWaitDurationSec()).thenReturn(30);
        lenient().when(config.getCircuitBreakerPermittedCallsInHalfOpen()).thenReturn(2);
    }

    @Test
    void createStorageReturnsElasticSearchStorageInstance() {
        ElasticSearchNode node = new ElasticSearchNode();
        node.setHost("http://localhost:9200");
        node.setAuthenticationType(AuthenticationType.NONE);

        when(config.getNodes()).thenReturn(List.of(node));
        when(config.getSeparation()).thenReturn("D");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        ElasticSearchStorageFactoryBean factory = new ElasticSearchStorageFactoryBean(config, null);

        EventLogWriter storage = factory.createStorage("testindex");

        assertThat(storage).isInstanceOf(ElasticSearchStorage.class);
    }

    @Test
    void createStorageWithLegacyConfigReturnsElasticSearchStorage() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("http://localhost:9200");
        lenient().when(config.getUsername()).thenReturn("elastic");
        lenient().when(config.getPassword()).thenReturn("password");
        when(config.getSeparation()).thenReturn("H");
        when(config.getMaximumRetries()).thenReturn(2);
        when(config.getMaxRetryTimeoutSec()).thenReturn(60);
        stubCircuitBreakerDefaults();

        ElasticSearchStorageFactoryBean factory = new ElasticSearchStorageFactoryBean(config, null);

        EventLogWriter storage = factory.createStorage("legacyindex");

        assertThat(storage).isInstanceOf(ElasticSearchStorage.class);
    }

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        ElasticSearchStorageFactoryBean factory = new ElasticSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("databaseName must not be null");
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        ElasticSearchStorageFactoryBean factory = new ElasticSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void constructorWithNullConfigThrowsException() {
        assertThatThrownBy(() -> new ElasticSearchStorageFactoryBean(null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("config must not be null");
    }

    @Test
    void createStorageWithNoNodesAndNoUrlThrowsException() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn(null);
        when(config.getSeparation()).thenReturn("H");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        ElasticSearchStorageFactoryBean factory = new ElasticSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testindex"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Elasticsearch configuration requires at least one node");
    }

    @Test
    void createStorageWithNoNodesAndEmptyUrlThrowsException() {
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("");
        when(config.getSeparation()).thenReturn("H");
        when(config.getMaximumRetries()).thenReturn(3);
        when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        stubCircuitBreakerDefaults();

        ElasticSearchStorageFactoryBean factory = new ElasticSearchStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testindex"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Elasticsearch configuration requires at least one node");
    }
}
