package com.onec.log.parser;

import com.onec.log.model.BracketsNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.SequenceInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BracketsListReaderTest {

    @Test
    void testReadAndPosition() throws IOException {
        String input = "{1, \"A\"}, {2, \"Б\"}";
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        
        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(bytes))) {
            BracketsNode node1 = reader.nextNode();
            assertNotNull(node1);
            assertEquals("1", node1.get(0).asString());
            assertEquals(8, reader.getPosition());
            
            BracketsNode node2 = reader.nextNode();
            assertNotNull(node2);
            assertEquals("2", node2.get(0).asString());
            assertEquals(19, reader.getPosition());
        }
    }
    
    @Test
    void testPositionWithMultiByteChars() throws IOException {
        String data = "{\"Русский\"}";
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        
        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(bytes))) {
            reader.nextNode();
            assertEquals(bytes.length, reader.getPosition());
        }
    }
    
    @Test
    void testGarbageSkipping() throws IOException {
        String input = "garbage{1}garbage{2}";
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        
        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(bytes))) {
            BracketsNode node1 = reader.nextNode();
            assertEquals("1", node1.get(0).asString());
            assertEquals(10, reader.getPosition());
            
            BracketsNode node2 = reader.nextNode();
            assertEquals("2", node2.get(0).asString());
            assertEquals(20, reader.getPosition());
        }
    }

    @Test
    void testIncompleteNode() throws IOException {
        String input = "{1, \"unfinished string";
        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)))) {
            assertNull(reader.nextNode());
        }
    }

    @Test
    void testEndOfStream() throws IOException {
        String input = "{1}";
        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)))) {
            assertFalse(reader.isEndOfStream());
            reader.nextNode();
            assertTrue(reader.isEndOfStream());
        }
    }

    @Test
    void testPositionWithSurrogatePair() throws IOException {
        // U+1F600 is encoded as a surrogate pair in Java (2 chars) and takes 4 bytes in UTF-8
        String emoji = "\uD83D\uDE00"; // U+1F600
        String data = "{\"" + emoji + "\"}";
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);

        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(bytes))) {
            BracketsNode node = reader.nextNode();
            assertNotNull(node);
            assertEquals(emoji, node.get(0).asString());
            assertEquals(bytes.length, reader.getPosition());
        }
    }

    @Test
    void testPositionWithMixedSurrogatePairsAndMultiByteChars() throws IOException {
        // Mix of ASCII (1 byte), Cyrillic (2 bytes), and emoji surrogate pair (4 bytes)
        String emoji = "\uD83D\uDE00"; // U+1F600
        String data = "{\"A\u0410" + emoji + "\"}";
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);

        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(bytes))) {
            BracketsNode node = reader.nextNode();
            assertNotNull(node);
            assertEquals("A\u0410" + emoji, node.get(0).asString());
            assertEquals(bytes.length, reader.getPosition());
        }
    }

    @Test
    void testReadNextNodeAsString() throws IOException {
        String input = "{1, \"val\"}";
        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)))) {
            String s = reader.nextNodeAsString();
            assertEquals("{1,\"val\"}", s.replaceAll("\\s", ""));
        }
    }

    @SuppressWarnings("null")
    @Test
    void testIncompleteNodeResumedOnNextRead() throws IOException {
        byte[] part1 = "{1, \"unfin".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "ished\"}".getBytes(StandardCharsets.UTF_8);

        var combined = new SequenceInputStream(Collections.enumeration(List.of(
                new ByteArrayInputStream(part1),
                new ByteArrayInputStream(new byte[0]),
                new ByteArrayInputStream(part2)
        )));

        try (BracketsListReader reader = new BracketsListReader(combined)) {
            BracketsNode node = reader.nextNode();
            assertNotNull(node);
            assertEquals("1", node.get(0).asString());
            assertEquals("unfinished", node.get(1).asString());
        }
    }

    @Test
    void testIncompleteNodeReturnNullThenResume() throws IOException {
        String incomplete = "{1, \"partial";
        try (BracketsListReader reader = new BracketsListReader(
                new ByteArrayInputStream(incomplete.getBytes(StandardCharsets.UTF_8)))) {
            assertNull(reader.nextNode());
            assertFalse(reader.isEndOfStream());
        }
    }

    @Test
    void testMultipleIncompleteResumes() throws IOException {
        String input = "{1}{2, \"text\"}{3}";
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);

        try (BracketsListReader reader = new BracketsListReader(new ByteArrayInputStream(bytes))) {
            BracketsNode node1 = reader.nextNode();
            assertNotNull(node1);
            assertEquals("1", node1.get(0).asString());

            BracketsNode node2 = reader.nextNode();
            assertNotNull(node2);
            assertEquals("2", node2.get(0).asString());
            assertEquals("text", node2.get(1).asString());

            BracketsNode node3 = reader.nextNode();
            assertNotNull(node3);
            assertEquals("3", node3.get(0).asString());

            assertNull(reader.nextNode());
        }
    }

    /**
     * The overflow guard now reports itself instead of looking like end of stream.
     *
     * <p>These two tests used to assert {@code assertNull(reader.nextNode())} — the old contract, in
     * which a discarded buffer was indistinguishable from a clean EOF and the error only surfaced on
     * the following call. {@code LgpReader} treats null as EOF, so the caller stopped reading the
     * file and counted no loss at all. Discarding the buffer is still right (the alternative is an
     * OOM); announcing it as "no more data" was not.
     */
    @Test
    void testMaxPendingDataSizeOverflow() throws IOException {
        int maxSize = 100;
        String oversized = "{" + "A".repeat(maxSize + 1);
        try (BracketsListReader reader = new BracketsListReader(new StringReader(oversized), 8192, maxSize)) {
            OversizedNodeException e = assertThrows(OversizedNodeException.class, reader::nextNode);

            assertEquals(maxSize + 2, e.getDroppedChars(), "должно сообщаться число отброшенных символов");
        }
    }

    @Test
    void testIoErrorStateAfterOverflow() throws IOException {
        int maxSize = 100;
        String oversized = "{" + "A".repeat(maxSize + 1);
        try (BracketsListReader reader = new BracketsListReader(new StringReader(oversized), 8192, maxSize)) {
            assertThrows(OversizedNodeException.class, reader::nextNode);

            // The reader stays in the error state, as before.
            assertThrows(IOException.class, reader::isEndOfStream);
            assertThrows(IOException.class, reader::nextNodeAsStringBuilder);
        }
    }

    @Test
    void testInvalidMaxPendingDataSizeShouldThrow() {
        var zeroSizeReader = new StringReader("");
        assertThrows(IllegalArgumentException.class,
                () -> new BracketsListReader(zeroSizeReader, 8192, 0));
        var negativeSizeReader = new StringReader("");
        assertThrows(IllegalArgumentException.class,
                () -> new BracketsListReader(negativeSizeReader, 8192, -1));
    }

    @Test
    void testBulkReadingLongQuotedString() throws IOException {
        String longContent = "A".repeat(20_000);
        String input = "{\"" + longContent + "\"}";
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);

        try (BracketsListReader reader = new BracketsListReader(
                new ByteArrayInputStream(bytes))) {
            BracketsNode node = reader.nextNode();
            assertNotNull(node);
            assertEquals(longContent, node.get(0).asString());
            assertEquals(bytes.length, reader.getPosition());
        }
    }

    @Test
    void testBulkReadingMultipleChunksWithQuoteAtBoundary() throws IOException {
        String before = "X".repeat(8191);
        String after = "Y".repeat(100);
        String input = "{\"" + before + "\"\"" + after + "\"}";
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);

        try (BracketsListReader reader = new BracketsListReader(
                new ByteArrayInputStream(bytes))) {
            BracketsNode node = reader.nextNode();
            assertNotNull(node);
            assertEquals(before + "\"" + after, node.get(0).asString());
            assertEquals(bytes.length, reader.getPosition());
        }
    }

    @Test
    void findQuoteScalar_emptyRange() {
        assertEquals(-1, BracketsListReader.findQuoteScalar(new char[0], 0, 0));
    }

    @Test
    void findQuoteScalar_noQuote() {
        char[] buf = "hello world".toCharArray();
        assertEquals(-1, BracketsListReader.findQuoteScalar(buf, 0, buf.length));
    }

    @Test
    void findQuoteScalar_quoteAtStart() {
        char[] buf = "\"hello".toCharArray();
        assertEquals(0, BracketsListReader.findQuoteScalar(buf, 0, buf.length));
    }

    @Test
    void findQuoteScalar_quoteAtEnd() {
        char[] buf = "hello\"".toCharArray();
        assertEquals(5, BracketsListReader.findQuoteScalar(buf, 0, buf.length));
    }

    @Test
    void findQuoteScalar_multipleQuotes() {
        char[] buf = "he\"ll\"o".toCharArray();
        assertEquals(2, BracketsListReader.findQuoteScalar(buf, 0, buf.length));
    }

    @Test
    void findQuoteScalar_subRange() {
        char[] buf = "he\"ll\"o".toCharArray();
        assertEquals(5, BracketsListReader.findQuoteScalar(buf, 3, buf.length));
    }

    @Test
    void findQuoteScalar_onlyQuote() {
        char[] buf = "\"".toCharArray();
        assertEquals(0, BracketsListReader.findQuoteScalar(buf, 0, 1));
    }

    @Test
    void findQuoteScalar_fromEqualsTo() {
        char[] buf = "\"abc".toCharArray();
        assertEquals(-1, BracketsListReader.findQuoteScalar(buf, 2, 2));
    }

    /**
     * Red while {@code droppedChars} carried {@code transient}: a {@code long} is serializable on its
     * own, so the modifier protected nothing and only zeroed the one payload the exception exists to
     * carry. Exceptions do cross serialization boundaries (remote invocation, some logging appenders),
     * and a report of "0 characters dropped" would be worse than no report at all.
     */
    @Test
    void oversizedNodeException_keepsItsPayloadAcrossSerialization() throws Exception {
        OversizedNodeException original = new OversizedNodeException("discarded", 4242L);

        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.ObjectOutputStream(bytes)) {
            out.writeObject(original);
        }
        OversizedNodeException restored;
        try (var in = new java.io.ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            restored = (OversizedNodeException) in.readObject();
        }

        assertEquals(4242L, restored.getDroppedChars(),
                "объём потери — единственная полезная нагрузка исключения, она обязана пережить сериализацию");
    }
}
