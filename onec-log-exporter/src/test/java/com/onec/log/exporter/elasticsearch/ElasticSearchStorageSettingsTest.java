package com.onec.log.exporter.elasticsearch;

import com.onec.log.exporter.auth.AuthenticationType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

class ElasticSearchStorageSettingsTest {

    @Test
    void testSettings() {
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        
        settings.setIndex("test-index");
        Assertions.assertEquals("test-index", settings.getIndex());
        
        settings.setSeparation("D");
        Assertions.assertEquals("D", settings.getSeparation());
        
        settings.setMaximumRetries(5);
        Assertions.assertEquals(5, settings.getMaximumRetries());
        
        Duration timeout = Duration.ofSeconds(10);
        settings.setMaxRetryTimeout(timeout);
        Assertions.assertEquals(timeout, settings.getMaxRetryTimeout());
        
        List<ElasticSearchNode> nodes = new ArrayList<>();
        nodes.add(new ElasticSearchNode("host", AuthenticationType.NONE, null, null, null, null));
        settings.getNodes().addAll(nodes);
        Assertions.assertEquals(nodes, settings.getNodes());
    }
}
