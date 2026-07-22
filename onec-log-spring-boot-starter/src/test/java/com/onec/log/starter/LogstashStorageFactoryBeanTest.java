package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.logstash.LogstashStorage;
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
import com.onec.log.starter.properties.OnecLogLogstashProperties;

@ExtendWith(MockitoExtension.class)
class LogstashStorageFactoryBeanTest {

    @Mock
    private OnecLogLogstashProperties config;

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
        lenient().when(config.getSeparation()).thenReturn("H");
        lenient().when(config.getMaximumRetries()).thenReturn(3);
        lenient().when(config.getMaxRetryTimeoutSec()).thenReturn(30);
        lenient().when(config.getBatchTimeoutSec()).thenReturn(60);
        stubRetryDefaults();
        stubCircuitBreakerDefaults();
        stubCursorDefaults();
    }

    @Test
    void constructorWithNullConfigThrowsException() {
        assertThatThrownBy(() -> new LogstashStorageFactoryBean(null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("config must not be null");
    }

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("databaseName must not be null");
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageWithWhitespaceDatabaseNameThrowsException() {
        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageReturnsLogstashStorageInstance() throws Exception {
        stubConfigDefaults();
        LogstashNode node = new LogstashNode();
        node.setHost("localhost:5044");
        when(config.getNodes()).thenReturn(List.of(node));

        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testindex")) {
            assertThat(storage).isInstanceOf(LogstashStorage.class);
        }
    }

    @Test
    void createStorageWithMultipleNodes() throws Exception {
        stubConfigDefaults();
        LogstashNode node1 = new LogstashNode();
        node1.setHost("node1:5044");

        LogstashNode node2 = new LogstashNode();
        node2.setHost("node2:5044");

        when(config.getNodes()).thenReturn(List.of(node1, node2));

        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("clusterindex")) {
            assertThat(storage).isInstanceOf(LogstashStorage.class);
        }
    }

    @Test
    void createStorageWithLegacyConfigReturnsLogstashStorage() throws Exception {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn("localhost:5044");

        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("legacyindex")) {
            assertThat(storage).isInstanceOf(LogstashStorage.class);
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void createStorageWithNoNodesAndInvalidUrlThrowsException(String url) {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(Collections.emptyList());
        when(config.getUrl()).thenReturn(url);

        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testindex"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Logstash configuration requires at least one node");
    }

    @Test
    void createStorageWithNullNodesAndValidUrlThrowsNpe() {
        stubConfigDefaults();
        when(config.getNodes()).thenReturn(null);
        lenient().when(config.getUrl()).thenReturn("localhost:5044");

        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        assertThatThrownBy(() -> factory.createStorage("testindex"))
                .isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "/var/lib/1cexporter/cursors"})
    void createStorageWithVariousCursorFilePathValues(String cursorFilePath) throws Exception {
        stubConfigDefaults();
        LogstashNode node = new LogstashNode();
        node.setHost("localhost:5044");
        when(config.getNodes()).thenReturn(List.of(node));
        when(config.getCursorFilePath()).thenReturn(cursorFilePath);

        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, null);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(LogstashStorage.class);
        }
    }

    @Test
    void createStorageWithMetrics() throws Exception {
        stubConfigDefaults();
        LogstashNode node = new LogstashNode();
        node.setHost("localhost:5044");
        when(config.getNodes()).thenReturn(List.of(node));

        ExportMetrics metrics = mock(ExportMetrics.class);
        LogstashStorageFactoryBean factory = new LogstashStorageFactoryBean(config, metrics);

        try (EventLogWriter storage = factory.createStorage("metricsindex")) {
            assertThat(storage).isInstanceOf(LogstashStorage.class);
        }
    }

}
