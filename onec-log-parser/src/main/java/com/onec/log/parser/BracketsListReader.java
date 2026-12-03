package com.onec.log.parser;

import com.onec.log.model.BracketsNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;

/**
 * Streaming reader for bracket-delimited 1C:Enterprise log format.
 *
 * <p>Reads nodes one at a time from an input stream, handling incomplete nodes
 * at stream boundaries (for live log tailing). Tracks UTF-8 byte position
 * for resumable reading.
 *
 * <p>When the stream ends mid-node (e.g., the log file is still being written),
 * the incomplete node is buffered internally. On the next call to any read method,
 * parsing resumes from the buffered data before reading new characters from the stream.
 *
 * <p>Thread safety: This class is NOT thread-safe. External synchronization
 * is required for concurrent access.
 *
 * @see BracketsParser
 */
public class BracketsListReader implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(BracketsListReader.class);
    private static final int LOOKAHEAD_BUFFER_SIZE = 8192;
    private static final int READ_BUFFER_SIZE = 65536;
    private static final int SCAN_BUFFER_SIZE = 8192;
    static final int DEFAULT_MAX_PENDING_DATA_SIZE = 10 * 1024 * 1024;

    private static final boolean VECTOR_API_AVAILABLE;
    static {
        boolean available = false;
        try {
            available = ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent();
        } catch (Exception _) {
            // ignored
        }
        VECTOR_API_AVAILABLE = available;
        if (!available) {
            logger.warn("Vector API (jdk.incubator.vector) is not available, using scalar fallback; "
                    + "start JVM with --add-modules=jdk.incubator.vector for SIMD acceleration");
        }
    }

    private final PushbackReader reader;
    private final int maxPendingDataSize;
    private boolean ioErrorOccurred;
    private boolean disposedValue;
    private StringBuilder incompleteNode;
    private long currentPosition = 0;
    private boolean lastWasHighSurrogate = false;
    private boolean prevLastWasHighSurrogate = false;
    private char[] scanBuf;
    private Object vectorSupportInstance;

    /**
     * Creates a reader from an input stream with default buffer size.
     *
     * @param stream the input stream to read from (UTF-8 encoded)
     */

    public BracketsListReader(InputStream stream) {
        this(new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8), READ_BUFFER_SIZE),
                LOOKAHEAD_BUFFER_SIZE);
    }

    /**
     * Creates a reader from a character stream with specified buffer size.
     *
     * @param stream the character stream to read from
     * @param bufferSize the lookahead buffer size for pushback operations
     */
    public BracketsListReader(Reader stream, int bufferSize) {
        this(stream, bufferSize, DEFAULT_MAX_PENDING_DATA_SIZE);
    }

    BracketsListReader(Reader stream, int bufferSize, int maxPendingDataSize) {
        if (maxPendingDataSize <= 0) {
            throw new IllegalArgumentException("maxPendingDataSize must be positive, got: " + maxPendingDataSize);
        }
        if (stream instanceof PushbackReader pushbackReader) {
            this.reader = pushbackReader;
        } else {
            this.reader = new PushbackReader(stream, bufferSize);
        }
        this.maxPendingDataSize = maxPendingDataSize;
        logger.trace("BracketsListReader initialized with buffer size: {}", bufferSize);
    }

    /**
     * Reads and returns the next complete node as a string.
     *
     * @return the node content including braces, or null if no complete node available
     * @throws IOException if an I/O error occurs
     */
    public String nextNodeAsString() throws IOException {
        StringBuilder itemBuilder = nextNodeAsStringBuilder();

        if (itemBuilder == null || itemBuilder.isEmpty()) {
            return null;
        }
        return itemBuilder.toString();
    }

    /**
     * Reads and parses the next complete node.
     *
     * @return the parsed node, or null if no complete node available
     * @throws IOException if an I/O error occurs
     */
    public BracketsNode nextNode() throws IOException {
        StringBuilder itemBuilder = nextNodeAsStringBuilder();

        if (itemBuilder == null || itemBuilder.isEmpty()) {
            return null;
        }
        return BracketsParser.parseBlock(itemBuilder, 0, -1);
    }

    /**
     * Returns the current byte position in the stream.
     *
     * <p>Position is tracked in UTF-8 bytes, accounting for multi-byte
     * characters and surrogate pairs.
     *
     * @return current byte offset from stream start
     */
    public long getPosition() {
        return currentPosition;
    }

    /**
     * Checks if the end of stream has been reached.
     *
     * @return true if no more data available
     * @throws IOException if an I/O error occurs or previous error state exists
     */
    public boolean isEndOfStream() throws IOException {
        if (ioErrorOccurred) {
            throw new IOException("Previous I/O error occurred; stream is in error state");
        }
        if (incompleteNode != null) {
            return false;
        }
        int c = readChar();
        if (c == -1) {
            return true;
        }
        unreadChar(c);
        return false;
    }

    /**
     * Reads and returns the next complete node as a StringBuilder.
     *
     * <p><b>Internal API:</b> This method is intended for use within the parser
     * module only. Use {@link #nextNodeAsString()} or {@link #nextNode()} for
     * public consumption.
     *
     * <p>If a previous call returned null due to an incomplete node at stream end,
     * that buffered data is passed to the new parser which resumes from it.
     *
     * @return the node content as StringBuilder, or null if no complete node available
     * @throws IOException if an I/O error occurs
     */
    public StringBuilder nextNodeAsStringBuilder() throws IOException {
        if (ioErrorOccurred) {
            throw new IOException("Previous I/O error occurred; stream is in error state");
        }

        var parser = new NodeParser(incompleteNode);
        incompleteNode = null;

        var result = parser.parse();
        return switch (result) {
            case ParseResult.CompleteNode(var nodeContent) -> nodeContent;
            case ParseResult.IncompleteNode(var buffered) -> {
                incompleteNode = buffered;
                yield null;
            }
            case ParseResult.Oversized(var droppedChars) -> {
                // The buffer is gone either way — the guard exists to prevent OOM. What changes is
                // that the caller learns about it now, with the amount, instead of seeing an EOF and
                // an unrelated I/O error on the following call.
                ioErrorOccurred = true;
                throw new OversizedNodeException(
                        "Pending data exceeded max size (" + maxPendingDataSize
                                + "), discarded " + droppedChars + " buffered characters to prevent OOM",
                        droppedChars);
            }
            case ParseResult.Empty _ -> null;
        };
    }

    /**
     * Result of a single node parse attempt.
     *
     * <p>A sealed hierarchy avoids shared mutable state between
     * {@link BracketsListReader} and {@link NodeParser}. The parser
     * produces a result; the reader consumes it.
     */
    private sealed interface ParseResult {
        record CompleteNode(StringBuilder content) implements ParseResult {}
        record IncompleteNode(StringBuilder buffered) implements ParseResult {}
        record Empty() implements ParseResult {}

        /** A single node outgrew the pending-data limit; its buffer was discarded. */
        record Oversized(long droppedChars) implements ParseResult {}
    }

    /**
     * Calculates UTF-8 byte count for a character (excluding surrogates).
     * For surrogate pairs, the full 4 bytes are counted in readChar().
     */
    private int getUtf8ByteCount(char c) {
        if (c < 0x80) return 1;
        if (c < 0x800) return 2;
        return 3;
    }

    private int readChar() throws IOException {
        int c = reader.read();
        if (c != -1) {
            char ch = (char) c;
            prevLastWasHighSurrogate = lastWasHighSurrogate;

            if (Character.isLowSurrogate(ch) && lastWasHighSurrogate) {
                currentPosition += 4;
                lastWasHighSurrogate = false;
            } else if (Character.isHighSurrogate(ch)) {
                lastWasHighSurrogate = true;
            } else {
                currentPosition += getUtf8ByteCount(ch);
                lastWasHighSurrogate = false;
            }
        }
        return c;
    }

    private void unreadChar(int c) throws IOException {
        if (c != -1) {
            char ch = (char) c;
            reader.unread(c);

            if (Character.isLowSurrogate(ch) && prevLastWasHighSurrogate) {
                currentPosition -= 4;
                lastWasHighSurrogate = prevLastWasHighSurrogate;
            } else if (Character.isHighSurrogate(ch)) {
                lastWasHighSurrogate = prevLastWasHighSurrogate;
            } else {
                currentPosition -= getUtf8ByteCount(ch);
                lastWasHighSurrogate = prevLastWasHighSurrogate;
            }
        }
    }

    /**
     * Node parser that receives buffered data via constructor
     * and returns parse result. May lazily initialize shared scan buffer
     * ({@code scanBuf}) and optional {@link VectorSupport} in the enclosing class
     * for SIMD-accelerated quoted string parsing.
     *
     * <p>Data flow:
     * <ol>
     *   <li>Characters from {@code resumeData} are consumed first (index 0..length)</li>
     *   <li>Once exhausted, characters are read from the underlying stream</li>
     *   <li>On completion, returns either {@link ParseResult.CompleteNode} or
     *       {@link ParseResult.IncompleteNode} with buffered content for next attempt</li>
     * </ol>
     */
    private class NodeParser {
        private final CharSequence resumeData;
        private int resumeIndex = 0;
        private final StringBuilder nodeBuffer = new StringBuilder(4096);
        private int bracketDepth = 0;
        private boolean inQuotedString = false;
        private boolean nodeStarted = false;

        NodeParser(CharSequence resumeData) {
            this.resumeData = resumeData;
        }

        /**
         * Advances the enclosing reader's byte {@code currentPosition} over {@code len} chars,
         * accounting for multi-byte UTF-8 and surrogate pairs. Only the parser advances the
         * scan position, so this lives here rather than on the outer class.
         */
        private void updatePositionBulk(char[] buf, int off, int len) {
            for (int i = off; i < off + len; i++) {
                char c = buf[i];
                if (Character.isLowSurrogate(c) && lastWasHighSurrogate) {
                    currentPosition += 4;
                    lastWasHighSurrogate = false;
                } else if (Character.isHighSurrogate(c)) {
                    lastWasHighSurrogate = true;
                } else {
                    currentPosition += getUtf8ByteCount(c);
                    lastWasHighSurrogate = false;
                }
            }
        }

        ParseResult parse() throws IOException {
            int charCode;
            while ((charCode = nextChar()) != -1) {
                char c = (char) charCode;

                if (!nodeStarted) {
                    if (c == '{') {
                        nodeStarted = true;
                        bracketDepth++;
                        nodeBuffer.append(c);
                    }
                    continue;
                }

                nodeBuffer.append(c);

                if (inQuotedString) {
                    if (c == '"') {
                        handleClosingQuote();
                    } else {
                        readQuotedStringBulk();
                    }
                } else if (handleStructuralChar(c)) {
                    return new ParseResult.CompleteNode(nodeBuffer);
                }
            }

            return saveIncompleteNode();
        }

        private void readQuotedStringBulk() throws IOException {
            if (resumeData != null && resumeIndex < resumeData.length()) {
                readQuotedFromResume();
                return;
            }

            ensureScanBuffer();
            while (true) {
                int read = reader.read(scanBuf, 0, scanBuf.length);
                if (read == -1) {
                    return;
                }
                if (read == 0) {
                    continue;
                }

                int quotePos = locateQuote(read);
                if (quotePos >= 0) {
                    emitMatchedQuote(quotePos, read);
                    return;
                }

                nodeBuffer.append(scanBuf, 0, read);
                updatePositionBulk(scanBuf, 0, read);
            }
        }

        /** Lazily allocates the scan buffer (and its vector support) on first bulk read. */
        private void ensureScanBuffer() {
            if (scanBuf == null) {
                scanBuf = new char[SCAN_BUFFER_SIZE];
                if (VECTOR_API_AVAILABLE) {
                    vectorSupportInstance = VectorSupport.create(scanBuf);
                }
            }
        }

        /** Index of the next {@code "} within {@code scanBuf[0..read)}, or -1; uses the Vector API when available. */
        private int locateQuote(int read) {
            if (VECTOR_API_AVAILABLE && vectorSupportInstance != null) {
                return VectorSupport.findQuote(vectorSupportInstance, scanBuf, 0, read);
            }
            return findQuoteScalar(scanBuf, 0, read);
        }

        /** Appends text up to and including the closing quote, unreads the remainder, and closes the string. */
        private void emitMatchedQuote(int quotePos, int read) throws IOException {
            if (quotePos > 0) {
                nodeBuffer.append(scanBuf, 0, quotePos);
                updatePositionBulk(scanBuf, 0, quotePos);
            }
            nodeBuffer.append('"');
            updatePositionBulk(scanBuf, quotePos, 1);

            if (quotePos + 1 < read) {
                reader.unread(scanBuf, quotePos + 1, read - quotePos - 1);
            }
            handleClosingQuote();
        }

        private void readQuotedFromResume() throws IOException {
            int start = resumeIndex;
            while (resumeIndex < resumeData.length()) {
                char c = resumeData.charAt(resumeIndex);
                if (c == '"') {
                    if (resumeIndex > start) {
                        nodeBuffer.append(resumeData, start, resumeIndex);
                    }
                    lastWasHighSurrogate = false;
                    nodeBuffer.append('"');
                    resumeIndex++;
                    handleClosingQuote();
                    return;
                }
                resumeIndex++;
            }
            if (start < resumeData.length()) {
                nodeBuffer.append(resumeData, start, resumeData.length());
                lastWasHighSurrogate = Character.isHighSurrogate(
                        resumeData.charAt(resumeData.length() - 1));
            }
        }

        private int nextChar() throws IOException {
            if (resumeData != null && resumeIndex < resumeData.length()) {
                char c = resumeData.charAt(resumeIndex++);
                lastWasHighSurrogate = Character.isHighSurrogate(c);
                return c;
            }
            return readChar();
        }

        private void pushBackChar(int charCode) throws IOException {
            if (resumeData != null && resumeIndex > 0 && resumeIndex <= resumeData.length()) {
                resumeIndex--;
            } else {
                unreadChar(charCode);
            }
        }

        private void handleClosingQuote() throws IOException {
            int nextCode = nextChar();
            if (nextCode != -1 && (char) nextCode == '"') {
                nodeBuffer.append('"');
            } else {
                inQuotedString = false;
                if (nextCode != -1) {
                    pushBackChar(nextCode);
                }
            }
        }

        private boolean handleStructuralChar(char c) {
            return switch (c) {
                case '{' -> {
                    bracketDepth++;
                    yield false;
                }
                case '}' -> --bracketDepth == 0;
                case '"' -> {
                    inQuotedString = true;
                    yield false;
                }
                default -> false;
            };
        }

        private ParseResult saveIncompleteNode() {
            if (nodeBuffer.isEmpty()) {
                return new ParseResult.Empty();
            }
            if (nodeBuffer.length() > maxPendingDataSize) {
                // Reported as its own result, not as Empty: Empty maps to null, and null is how the
                // reader signals end of file, so a discarded chunk used to read as a clean EOF.
                return new ParseResult.Oversized(nodeBuffer.length());
            }
            return new ParseResult.IncompleteNode(nodeBuffer);
        }
    }

    // Visible for testing
    static int findQuoteScalar(char[] buf, int from, int to) {
        for (int i = from; i < to; i++) {
            if (buf[i] == '"') return i;
        }
        return -1;
    }

    // Package-private (not private): visible for the perf benchmark / tests, so the SIMD quote-scan
    // path can be measured and exercised directly, mirroring the "visible for testing" findQuoteScalar.
    static final class VectorSupport {
        private final java.lang.foreign.MemorySegment segment;

        private static final jdk.incubator.vector.VectorSpecies<Short> SPECIES =
            jdk.incubator.vector.ShortVector.SPECIES_PREFERRED;
        private static final jdk.incubator.vector.ShortVector QUOTE_VECTOR =
            jdk.incubator.vector.ShortVector.broadcast(SPECIES, (short) '"');

        private VectorSupport(char[] buf) {
            this.segment = java.lang.foreign.MemorySegment.ofArray(buf);
        }

        static Object create(char[] buf) {
            return new VectorSupport(buf);
        }

        static int findQuote(Object instance, char[] buf, int from, int to) {
            var support = (VectorSupport) instance;
            int i = from;
            int len = to - from;
            int vectorLen = SPECIES.length();
            if (len >= vectorLen) {
                int bound = from + SPECIES.loopBound(len);
                for (; i < bound; i += vectorLen) {
                    var v = jdk.incubator.vector.ShortVector.fromMemorySegment(
                        SPECIES, support.segment,
                        (long) i * Character.BYTES, java.nio.ByteOrder.nativeOrder());
                    var mask = v.eq(QUOTE_VECTOR);
                    if (mask.anyTrue()) {
                        return i + mask.firstTrue();
                    }
                }
            }
            return findQuoteScalar(buf, i, to);
        }
    }

    @Override
    public void close() {
        if (!disposedValue) {
            try {
                reader.close();
                logger.trace("BracketsListReader closed at position: {}", currentPosition);
            } catch (IOException e) {
                logger.debug("Error closing BracketsListReader", e);
            }
            incompleteNode = null;
            scanBuf = null;
            vectorSupportInstance = null;
            disposedValue = true;
        }
    }
}
