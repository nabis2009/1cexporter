package com.onec.log.exporter.logstash;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LogstashStorageSettingsTest {

    @Test
    void defaultValues_shouldBeSet() {
        var settings = new LogstashStorageSettings();

        assertTrue(settings.getNodes().isEmpty());
        assertEquals("", settings.getIndex());
        assertEquals("", settings.getSeparation());
        assertEquals(LogstashStorageSettings.DEFAULT_MAXIMUM_RETRIES, settings.getMaximumRetries());
        assertEquals(Duration.ofSeconds(LogstashStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC), settings.getMaxRetryTimeout());
        assertEquals(Duration.ofSeconds(LogstashStorageSettings.DEFAULT_BATCH_TIMEOUT_SEC), settings.getBatchTimeout());
        assertEquals("", settings.getCursorIndex());
    }

    @Test
    void setNodes_shouldWork() {
        var settings = new LogstashStorageSettings();
        var node = LogstashNode.builder()
                .host("localhost:5044")
                .build();

        settings.setNodes(List.of(node));

        assertEquals(1, settings.getNodes().size());
        assertEquals("localhost:5044", settings.getNodes().getFirst().getHost());
    }

    @Test
    void setIndex_shouldWork() {
        var settings = new LogstashStorageSettings();

        settings.setIndex("my-index");

        assertEquals("my-index", settings.getIndex());
    }

    @Test
    void setSeparation_shouldWork() {
        var settings = new LogstashStorageSettings();

        settings.setSeparation("D");

        assertEquals("D", settings.getSeparation());
    }

    @Test
    void setMaximumRetries_shouldWork() {
        var settings = new LogstashStorageSettings();

        settings.setMaximumRetries(5);

        assertEquals(5, settings.getMaximumRetries());
    }

    @Test
    void setMaxRetryTimeout_shouldWork() {
        var settings = new LogstashStorageSettings();

        settings.setMaxRetryTimeout(Duration.ofMinutes(1));

        assertEquals(Duration.ofMinutes(1), settings.getMaxRetryTimeout());
    }

    @Test
    void setBatchTimeout_shouldWork() {
        var settings = new LogstashStorageSettings();

        settings.setBatchTimeout(Duration.ofMinutes(2));

        assertEquals(Duration.ofMinutes(2), settings.getBatchTimeout());
    }

    @Test
    void setCursorIndex_shouldWork() {
        var settings = new LogstashStorageSettings();

        settings.setCursorIndex("custom-cursor-index");

        assertEquals("custom-cursor-index", settings.getCursorIndex());
    }

    @Test
    void defaultSocketBufferSize_shouldBe65536() {
        var settings = new LogstashStorageSettings();
        assertEquals(65536, settings.getSocketBufferSize());
    }

    @Test
    void setSocketBufferSize_shouldWork() {
        var settings = new LogstashStorageSettings();
        settings.setSocketBufferSize(131072);
        assertEquals(131072, settings.getSocketBufferSize());
    }

    @Test
    void defaultKeepAliveEnabled_shouldBeTrue() {
        var settings = new LogstashStorageSettings();
        assertTrue(settings.isKeepAliveEnabled());
    }

    @Test
    void setKeepAliveEnabled_shouldWork() {
        var settings = new LogstashStorageSettings();
        settings.setKeepAliveEnabled(false);
        assertFalse(settings.isKeepAliveEnabled());
    }

    @Test
    void constants_shouldHaveCorrectValues() {
        assertEquals(2, LogstashStorageSettings.DEFAULT_MAXIMUM_RETRIES);
        assertEquals(30, LogstashStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC);
        assertEquals(60, LogstashStorageSettings.DEFAULT_BATCH_TIMEOUT_SEC);
        assertEquals(65536, LogstashStorageSettings.DEFAULT_SOCKET_BUFFER_SIZE);
    }
}
