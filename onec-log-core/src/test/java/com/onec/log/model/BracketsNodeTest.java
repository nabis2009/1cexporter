package com.onec.log.model;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class BracketsNodeTest {

    @Test
    void testContainerNodeCreation() {
        BracketsNode node = new BracketsNode();
        assertFalse(node.isValueNode());
        assertNull(node.getText());
        assertNotNull(node.getNodes());
        assertEquals(0, node.getCount());
    }

    @Test
    void testValueNodeCreation() {
        BracketsNode node = new BracketsNode("test");
        assertTrue(node.isValueNode());
        assertEquals("test", node.getText());
        assertNotNull(node.getNodes());
        assertEquals(0, node.getCount());
    }

    @Test
    void testAddAndGetNodes() {
        BracketsNode root = new BracketsNode();
        BracketsNode child1 = new BracketsNode("1");
        BracketsNode child2 = new BracketsNode("2");

        root.addNode(child1);
        root.addNode(child2);

        assertEquals(2, root.getCount());
        assertSame(child1, root.get(0));
        assertSame(child2, root.get(1));
    }

    @Test
    void testGetNodeByAddress() {
        BracketsNode root = new BracketsNode();

        BracketsNode subList = new BracketsNode();
        subList.addNode(new BracketsNode("A"));
        subList.addNode(new BracketsNode("B"));

        root.addNode(subList);
        root.addNode(new BracketsNode("C"));

        assertEquals("A", root.getNode(0, 0).getText());
        assertEquals("B", root.getNode(0, 1).getText());
        assertEquals("C", root.getNode(1).getText());
    }

    @Test
    void testConversions() {
        assertEquals("text", new BracketsNode("text").asString());
        assertEquals(123, new BracketsNode("123").asInt().orElseThrow());
        assertEquals(123L, new BracketsNode("123").asLong().orElseThrow());
        assertEquals((short) 123, new BracketsNode("123").asShort().orElseThrow());
        assertEquals(123.45, new BracketsNode("123.45").asDouble().orElseThrow());

        assertTrue(new BracketsNode("1").asBoolean().orElseThrow());
        assertFalse(new BracketsNode("0").asBoolean().orElseThrow());
        assertTrue(new BracketsNode("true").asBoolean().orElseThrow());

        UUID uuid = UUID.randomUUID();
        assertEquals(uuid, new BracketsNode(uuid.toString()).asUUID().orElseThrow());
    }

    @Test
    void testNumericConversionsWithInvalidValues() {
        // Invalid values return Optional.empty()
        assertTrue(new BracketsNode("not_a_number").asInt().isEmpty());
        assertTrue(new BracketsNode("not_a_number").asLong().isEmpty());
        assertTrue(new BracketsNode("not_a_number").asShort().isEmpty());
        assertTrue(new BracketsNode("not_a_number").asDouble().isEmpty());

        // Null/blank values return Optional.empty()
        assertTrue(new BracketsNode(null).asInt().isEmpty());
        assertTrue(new BracketsNode("").asInt().isEmpty());
        assertTrue(new BracketsNode("   ").asInt().isEmpty());
    }

    @Test
    void testUUIDConversionsWithInvalidValues() {
        // Invalid UUID format returns Optional.empty()
        assertTrue(new BracketsNode("not_a_uuid").asUUID().isEmpty());
        assertTrue(new BracketsNode("12345").asUUID().isEmpty());

        // Null/blank values return Optional.empty()
        assertTrue(new BracketsNode(null).asUUID().isEmpty());
        assertTrue(new BracketsNode("").asUUID().isEmpty());
        assertTrue(new BracketsNode("   ").asUUID().isEmpty());
    }

    @Test
    void testBooleanConversionException() {
        BracketsNode node = new BracketsNode(); // Not a value node
        assertTrue(node.asBoolean().isEmpty());
    }

    @Test
    void testToString() {
        assertEquals("value", new BracketsNode("value").toString());

        BracketsNode container = new BracketsNode();
        container.addNode(new BracketsNode("1"));
        assertEquals("Count = 1", container.toString());
    }
    
    @Test
    void testIterator() {
        BracketsNode root = new BracketsNode();
        root.addNode(new BracketsNode("1"));
        root.addNode(new BracketsNode("2"));

        int count = 0;
        for (BracketsNode node : root) {
            count++;
            assertNotNull(node);
        }
        assertEquals(2, count);
    }
}