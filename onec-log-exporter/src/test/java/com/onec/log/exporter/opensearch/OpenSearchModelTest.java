package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OpenSearchModelTest {

    @Test
    void openSearchNode_shouldHideSecretFieldsInToString() {
        var node = new OpenSearchNode(
                "http://localhost:9200",
                AuthenticationType.BASIC,
                "id-123",
                "secret-api-key",
                "admin",
                "secret-password"
        );

        String toString = node.toString();

        assertFalse(toString.contains("secret-api-key"), "apiKey should be excluded from toString");
        assertFalse(toString.contains("secret-password"), "password should be excluded from toString");
        assertTrue(toString.contains("http://localhost:9200"), "host should be in toString");
        assertTrue(toString.contains("admin"), "userName should be in toString");
    }

    @Test
    void openSearchNode_equality_shouldBeBasedOnHost() {
        var node1 = new OpenSearchNode("http://localhost:9200", AuthenticationType.BASIC, "id1", "key1", "user1", "pass1");
        var node2 = new OpenSearchNode("http://localhost:9200", AuthenticationType.NONE, "id2", "key2", "user2", "pass2");
        var node3 = new OpenSearchNode("http://localhost:9201", AuthenticationType.BASIC, "id1", "key1", "user1", "pass1");

        assertEquals(node1, node2, "Nodes with same host should be equal");
        assertNotEquals(node1, node3, "Nodes with different hosts should not be equal");
        assertEquals(node1.hashCode(), node2.hashCode(), "Equal nodes should have same hashCode");
    }

    @Test
    void openSearchAuthenticationType_fromInt_shouldWork() {
        assertEquals(AuthenticationType.NONE, AuthenticationType.fromInt(0));
        assertEquals(AuthenticationType.BASIC, AuthenticationType.fromInt(1));
        assertEquals(AuthenticationType.API_KEY, AuthenticationType.fromInt(2));
    }

    @Test
    void openSearchAuthenticationType_fromInt_withInvalidValue_shouldThrow() {
        assertThrows(IllegalArgumentException.class, () -> AuthenticationType.fromInt(99));
    }

    @Test
    void openSearchAuthenticationType_getValue_shouldReturnCorrectValues() {
        assertEquals(0, AuthenticationType.NONE.getValue());
        assertEquals(1, AuthenticationType.BASIC.getValue());
        assertEquals(2, AuthenticationType.API_KEY.getValue());
    }

    @Test
    void openSearchStorageException_shouldPreserveCause() {
        var cause = new RuntimeException("Original error");
        var exception = new OpenSearchStorageException("Storage failed", cause);

        assertEquals("Storage failed", exception.getMessage());
        assertEquals(cause, exception.getCause());
    }

    @Test
    void openSearchStorageException_withMessageOnly_shouldWork() {
        var exception = new OpenSearchStorageException("Connection failed");

        assertEquals("Connection failed", exception.getMessage());
        assertNull(exception.getCause());
    }
}
