package com.onec.log.exporter.elasticsearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.core.util.ObjectMapperFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class ElasticSearchModelTest {

    @Test
    void testNodeModel() {
        ElasticSearchNode node = new ElasticSearchNode(
            "host", AuthenticationType.BASIC, "id", "key", "user", "pass"
        );

        Assertions.assertEquals("host", node.getHost());
        Assertions.assertEquals(AuthenticationType.BASIC, node.getAuthenticationType());
        Assertions.assertEquals("user", node.getUserName());
        Assertions.assertEquals("pass", node.getPassword());
        Assertions.assertEquals("id", node.getId());
        Assertions.assertEquals("key", node.getApiKey());
    }

    @Test
    void testException() {
        ElasticSearchStorageException ex = new ElasticSearchStorageException("msg");
        Assertions.assertEquals("msg", ex.getMessage());

        Exception cause = new Exception("cause");
        ElasticSearchStorageException exWithCause = new ElasticSearchStorageException("msg", cause);
        Assertions.assertEquals("msg", exWithCause.getMessage());
        Assertions.assertEquals(cause, exWithCause.getCause());
    }

    @Test
    void testToStringDoesNotExposeCredentials() {
        String secretApiKey = "super-secret-api-key-12345";
        String secretPassword = "super-secret-password-67890";

        ElasticSearchNode node = new ElasticSearchNode(
            "localhost:9200",
            AuthenticationType.API_KEY,
            "node-id",
            secretApiKey,
            "admin",
            secretPassword
        );

        String toString = node.toString();

        Assertions.assertFalse(toString.contains(secretApiKey),
            "toString() must not contain apiKey value");
        Assertions.assertFalse(toString.contains(secretPassword),
            "toString() must not contain password value");
        Assertions.assertTrue(toString.contains("localhost:9200"),
            "toString() should contain host");
        Assertions.assertTrue(toString.contains("admin"),
            "toString() should contain userName");
    }

    @Test
    void testJsonSerializationDoesNotExposeCredentials() throws JacksonException {
        String secretApiKey = "super-secret-api-key-12345";
        String secretPassword = "super-secret-password-67890";

        ElasticSearchNode node = new ElasticSearchNode(
            "localhost:9200",
            AuthenticationType.BASIC,
            "node-id",
            secretApiKey,
            "admin",
            secretPassword
        );

        JsonMapper mapper = ObjectMapperFactory.createDefault();
        String json = mapper.writeValueAsString(node);

        Assertions.assertFalse(json.contains(secretApiKey),
            "JSON serialization must not contain apiKey value");
        Assertions.assertFalse(json.contains(secretPassword),
            "JSON serialization must not contain password value");
        Assertions.assertTrue(json.contains("localhost:9200"),
            "JSON should contain host");
        Assertions.assertTrue(json.contains("admin"),
            "JSON should contain userName");
    }

    @Test
    void testJsonDeserializationAcceptsCredentials() throws JacksonException {
        String json = """
            {
                "host": "localhost:9200",
                "authenticationType": "BASIC",
                "id": "node-id",
                "apiKey": "my-api-key",
                "userName": "admin",
                "password": "my-password"
            }
            """;

        JsonMapper mapper = ObjectMapperFactory.createDefault();
        ElasticSearchNode node = mapper.readValue(json, ElasticSearchNode.class);

        Assertions.assertEquals("localhost:9200", node.getHost());
        Assertions.assertEquals("my-api-key", node.getApiKey());
        Assertions.assertEquals("my-password", node.getPassword());
    }
}
