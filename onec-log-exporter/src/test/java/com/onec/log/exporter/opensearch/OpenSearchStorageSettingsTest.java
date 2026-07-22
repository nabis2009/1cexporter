package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OpenSearchStorageSettingsTest {

    @Test
    void defaultValues_shouldBeSet() {
        var settings = new OpenSearchStorageSettings();

        assertTrue(settings.getNodes().isEmpty());
        assertEquals("", settings.getIndex());
        assertEquals("", settings.getSeparation());
        assertEquals(com.onec.log.exporter.auth.AbstractStorageSettings.DEFAULT_MAXIMUM_RETRIES, settings.getMaximumRetries());
        assertEquals(Duration.ofSeconds(com.onec.log.exporter.auth.AbstractStorageSettings.DEFAULT_MAX_RETRY_TIMEOUT_SEC), settings.getMaxRetryTimeout());
    }

    @Test
    void setNodes_shouldWork() {
        var settings = new OpenSearchStorageSettings();
        var node = new OpenSearchNode("http://localhost:9200", AuthenticationType.NONE, null, null, null, null);

        settings.setNodes(List.of(node));

        assertEquals(1, settings.getNodes().size());
        assertEquals("http://localhost:9200", settings.getNodes().get(0).getHost());
    }

    @Test
    void setIndex_shouldWork() {
        var settings = new OpenSearchStorageSettings();

        settings.setIndex("my-index");

        assertEquals("my-index", settings.getIndex());
    }

    @Test
    void setSeparation_shouldWork() {
        var settings = new OpenSearchStorageSettings();

        settings.setSeparation("D");

        assertEquals("D", settings.getSeparation());
    }

    @Test
    void setMaximumRetries_shouldWork() {
        var settings = new OpenSearchStorageSettings();

        settings.setMaximumRetries(5);

        assertEquals(5, settings.getMaximumRetries());
    }

    @Test
    void setMaxRetryTimeout_shouldWork() {
        var settings = new OpenSearchStorageSettings();

        settings.setMaxRetryTimeout(Duration.ofMinutes(1));

        assertEquals(Duration.ofMinutes(1), settings.getMaxRetryTimeout());
    }
}
