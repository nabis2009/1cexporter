package com.onec.log.manager;

import com.onec.log.core.StorageType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class ConfigurationTest {

    @Test
    void testDefaultValues() {
        Configuration config = new Configuration();

        assertNotNull(config.getClstFolders());
        assertTrue(config.getClstFolders().isEmpty());
        assertEquals(StorageType.NONE, config.getStorageType());
        assertEquals(1000, config.getPortion());
        assertEquals(1, config.getWritingMaxDop());
        assertEquals(2, config.getCollectedFactor());
        assertFalse(config.isLoadArchive());
        assertEquals(5, config.getReadingTimeout());
        assertEquals(Instant.EPOCH, config.getSkipEventsBeforeDate());
        assertEquals("", config.getTimeZone());
        assertEquals("", config.getClickHouseConnectionString());
        assertNotNull(config.getElasticSearchNodes());
        assertTrue(config.getElasticSearchNodes().isEmpty());
        assertEquals("H", config.getElasticSearchSeparation());
        assertEquals(3, config.getElasticSearchMaximumRetries());
        assertEquals(30, config.getElasticSearchMaxRetryTimeoutSec());
    }

    @Test
    void testSettersAndGetters() {
        Configuration config = new Configuration();
        ClstFolder folder = new ClstFolder();
        folder.setFolder("/tmp/test");
        config.setClstFolders(Collections.singletonList(folder));
        config.setStorageType(StorageType.CLICKHOUSE);
        config.setPortion(500);
        config.setWritingMaxDop(4);
        config.setCollectedFactor(5);
        config.setLoadArchive(true);
        config.setReadingTimeout(10);
        Instant now = Instant.now();
        config.setSkipEventsBeforeDate(now);
        config.setTimeZone("UTC");
        config.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");
        config.setElasticSearchSeparation("M");
        config.setElasticSearchMaximumRetries(5);
        config.setElasticSearchMaxRetryTimeoutSec(60);

        assertEquals(1, config.getClstFolders().size());
        assertEquals("/tmp/test", config.getClstFolders().get(0).getFolder());
        assertEquals(StorageType.CLICKHOUSE, config.getStorageType());
        assertEquals(500, config.getPortion());
        assertEquals(4, config.getWritingMaxDop());
        assertEquals(5, config.getCollectedFactor());
        assertTrue(config.isLoadArchive());
        assertEquals(10, config.getReadingTimeout());
        assertEquals(now, config.getSkipEventsBeforeDate());
        assertEquals("UTC", config.getTimeZone());
        assertEquals("jdbc:clickhouse://localhost:8123", config.getClickHouseConnectionString());
        assertEquals("M", config.getElasticSearchSeparation());
        assertEquals(5, config.getElasticSearchMaximumRetries());
        assertEquals(60, config.getElasticSearchMaxRetryTimeoutSec());
    }

    @Test
    void testToString_masksClickHouseConnectionString() {
        Configuration config = new Configuration();
        config.setClickHouseConnectionString("jdbc:clickhouse://user:password@host:8123");

        String result = config.toString();

        assertFalse(result.contains("password"));
        assertTrue(result.contains("[PROTECTED]"));
    }

    @Test
    void testToString_masksElasticSearchNodes() {
        Configuration config = new Configuration();
        com.onec.log.exporter.elasticsearch.ElasticSearchNode node =
                new com.onec.log.exporter.elasticsearch.ElasticSearchNode();
        node.setHost("http://localhost:9200");
        config.setElasticSearchNodes(Collections.singletonList(node));

        String result = config.toString();

        assertFalse(result.contains("localhost:9200"));
        assertTrue(result.contains("1 node(s), PROTECTED"));
    }
}
