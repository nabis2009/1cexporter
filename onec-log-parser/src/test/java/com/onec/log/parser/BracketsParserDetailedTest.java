package com.onec.log.parser;

import com.onec.log.model.BracketsNode;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class BracketsParserDetailedTest {

    @Test
    void testEmptyBlock() {
        BracketsNode node = BracketsParser.parseBlock("{}");
        Assertions.assertEquals(0, node.getCount());
    }

    @Test
    void testNestedBlocks() {
        BracketsNode node = BracketsParser.parseBlock("{1, {2, 3}, 4}");
        Assertions.assertEquals(3, node.getCount());
        Assertions.assertEquals(1, node.get(0).asInt().orElseThrow());
        Assertions.assertEquals(2, node.get(1).getCount());
        Assertions.assertEquals(2, node.get(1).get(0).asInt().orElseThrow());
        Assertions.assertEquals(4, node.get(2).asInt().orElseThrow());
    }

    @Test
    void testEscapedQuotes() {
        // 1C format uses "" for escaped quote
        // String literal for [String with "quote"] is ["String with ""quote"""]
        BracketsNode node = BracketsParser.parseBlock("{\"String with \"\"quote\"\"\"}");
        Assertions.assertEquals(1, node.getCount());
        Assertions.assertEquals("String with \"quote\"", node.get(0).asString());
    }

    @Test
    void testMultipleStrings() {
        BracketsNode node = BracketsParser.parseBlock("{\"S1\", \"S2\", \"\"}");
        Assertions.assertEquals(3, node.getCount());
        Assertions.assertEquals("S1", node.get(0).asString());
        Assertions.assertEquals("S2", node.get(1).asString());
        Assertions.assertEquals("", node.get(2).asString());
    }

    @Test
    void testAsMethods() {
        BracketsNode node = BracketsParser.parseBlock("{1, \"str\", 1.5}");
        Assertions.assertEquals(1, node.get(0).asInt().orElseThrow());
        Assertions.assertEquals(1L, node.get(0).asLong().orElseThrow());
        Assertions.assertEquals("str", node.get(1).asString());
        // asInt and asLong on non-numbers return Optional.empty()
        Assertions.assertTrue(node.get(1).asInt().isEmpty());
        Assertions.assertTrue(node.get(1).asLong().isEmpty());
    }

    @Test
    void testParseBlockWithStartIndex() {
        StringBuilder sb = new StringBuilder("GARBAGE{1,2}{3}");
        BracketsNode node = BracketsParser.parseBlock(sb, 7, 12);
        Assertions.assertEquals(2, node.getCount());
        Assertions.assertEquals(1, node.get(0).asInt().orElseThrow());
        Assertions.assertEquals(2, node.get(1).asInt().orElseThrow());
    }

    @Test
    void testParseBlockWithEndIndexMinusOne() {
        StringBuilder sb = new StringBuilder("prefix{42}");
        BracketsNode node = BracketsParser.parseBlock(sb, 6, -1);
        Assertions.assertEquals(1, node.getCount());
        Assertions.assertEquals(42, node.get(0).asInt().orElseThrow());
    }

    @Test
    void testParseBlockWithStartAndEndIndex() {
        StringBuilder sb = new StringBuilder("{A}{B}{C}");
        BracketsNode node = BracketsParser.parseBlock(sb, 3, 6);
        Assertions.assertEquals(1, node.getCount());
        Assertions.assertEquals("B", node.get(0).asString());
    }
}
