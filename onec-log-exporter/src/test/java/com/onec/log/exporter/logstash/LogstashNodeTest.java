package com.onec.log.exporter.logstash;

import com.onec.log.core.util.ObjectMapperFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class LogstashNodeTest {

    private final JsonMapper objectMapper = ObjectMapperFactory.createDefault();

    @Test
    void defaultValues_shouldBeSet() {
        var node = new LogstashNode();

        assertNull(node.getHost());
        assertTrue(node.isSslVerificationEnabled());
        assertEquals(LogstashNode.DEFAULT_CONNECT_TIMEOUT, node.getConnectTimeout());
        assertEquals(LogstashNode.DEFAULT_SOCKET_TIMEOUT, node.getSocketTimeout());
    }

    @Test
    void builder_shouldSetAllFields() {
        var node = LogstashNode.builder()
                .host("localhost:5044")
                .sslVerificationEnabled(false)
                .connectTimeout(Duration.ofSeconds(5))
                .socketTimeout(Duration.ofSeconds(15))
                .build();

        assertEquals("localhost:5044", node.getHost());
        assertFalse(node.isSslVerificationEnabled());
        assertEquals(Duration.ofSeconds(5), node.getConnectTimeout());
        assertEquals(Duration.ofSeconds(15), node.getSocketTimeout());
    }

    @Test
    void builder_shouldUseDefaultsWhenNotSet() {
        var node = LogstashNode.builder()
                .host("localhost:5044")
                .build();

        assertEquals("localhost:5044", node.getHost());
        assertTrue(node.isSslVerificationEnabled());
        assertEquals(LogstashNode.DEFAULT_CONNECT_TIMEOUT, node.getConnectTimeout());
        assertEquals(LogstashNode.DEFAULT_SOCKET_TIMEOUT, node.getSocketTimeout());
    }

    @Test
    void equalsAndHashCode_shouldBeBasedOnHost() {
        var node1 = new LogstashNode();
        node1.setHost("localhost:5044");

        var node2 = new LogstashNode();
        node2.setHost("localhost:5044");

        assertEquals(node1, node2);
        assertEquals(node1.hashCode(), node2.hashCode());
    }

    @Test
    void equalsAndHashCode_shouldDifferForDifferentHosts() {
        var node1 = new LogstashNode();
        node1.setHost("localhost:5044");

        var node2 = new LogstashNode();
        node2.setHost("localhost:5045");

        assertNotEquals(node1, node2);
    }

    @Test
    void getHostName_shouldParseHostFromHostPort() {
        var node = LogstashNode.builder().host("myhost:5044").build();
        assertEquals("myhost", node.getHostName());
    }

    @Test
    void getHostName_shouldReturnFullHostWhenNoPort() {
        var node = LogstashNode.builder().host("myhost").build();
        assertEquals("myhost", node.getHostName());
    }

    @Test
    void getHostName_shouldReturnEmptyForNull() {
        var node = new LogstashNode();
        assertEquals("", node.getHostName());
    }

    @Test
    void getHostName_shouldReturnEmptyForBlank() {
        var node = LogstashNode.builder().host("  ").build();
        assertEquals("", node.getHostName());
    }

    @Test
    void getPort_shouldParsePortFromHostPort() {
        var node = LogstashNode.builder().host("myhost:9200").build();
        assertEquals(9200, node.getPort());
    }

    @Test
    void getPort_shouldReturnDefaultWhenNoPort() {
        var node = LogstashNode.builder().host("myhost").build();
        assertEquals(LogstashNode.DEFAULT_PORT, node.getPort());
    }

    @Test
    void getPort_shouldReturnDefaultForInvalidPort() {
        var node = LogstashNode.builder().host("myhost:abc").build();
        assertEquals(LogstashNode.DEFAULT_PORT, node.getPort());
    }

    @Test
    void getPort_shouldReturnDefaultForNullHost() {
        var node = new LogstashNode();
        assertEquals(LogstashNode.DEFAULT_PORT, node.getPort());
    }

    @Test
    void toString_shouldContainHost() {
        var node = LogstashNode.builder()
                .host("localhost:5044")
                .build();

        String toString = node.toString();
        assertTrue(toString.contains("localhost:5044"));
    }

    @Test
    void jsonSerialization_shouldContainHost() throws JacksonException {
        var node = LogstashNode.builder()
                .host("localhost:5044")
                .build();

        String json = objectMapper.writeValueAsString(node);
        assertTrue(json.contains("localhost:5044"));
    }

    @Test
    void jsonDeserialization_shouldReadFields() throws JacksonException {
        String json = """
                {
                    "host": "localhost:5044"
                }
                """;

        var node = objectMapper.readValue(json, LogstashNode.class);
        assertEquals("localhost:5044", node.getHost());
    }

    @Test
    void builder_shouldUseDefaultsForNullDurations() {
        var node = LogstashNode.builder()
                .host("localhost:5044")
                .connectTimeout(null)
                .socketTimeout(null)
                .build();

        assertEquals(LogstashNode.DEFAULT_CONNECT_TIMEOUT, node.getConnectTimeout());
        assertEquals(LogstashNode.DEFAULT_SOCKET_TIMEOUT, node.getSocketTimeout());
    }

    @Test
    void constants_shouldHaveCorrectValues() {
        assertEquals(LogstashNode.DEFAULT_CONNECT_TIMEOUT, Duration.ofSeconds(10));
        assertEquals(LogstashNode.DEFAULT_SOCKET_TIMEOUT, Duration.ofSeconds(30));
        assertEquals(5044, LogstashNode.DEFAULT_PORT);
    }
}
