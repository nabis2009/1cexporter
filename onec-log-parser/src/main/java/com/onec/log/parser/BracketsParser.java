package com.onec.log.parser;

import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.BracketsNode;

/**
 * Parser for 1C:Enterprise bracket-delimited text format.
 *
 * <p>Parses nested structures like {@code {field1,field2,{nested},"string value"}}
 * into {@link BracketsNode} tree representation.
 *
 * <p>Format rules:
 * <ul>
 *   <li>Curly braces delimit nodes: {@code { }}</li>
 *   <li>Comma separates values within a node</li>
 *   <li>Quoted strings use double-quote escaping: {@code "He said ""hello"""}</li>
 *   <li>Unquoted values are parsed as simple strings</li>
 * </ul>
 *
 * <p>This class is thread-safe and stateless.
 */
public class BracketsParser {

    private BracketsParser() {
        throw new IllegalStateException("Utility class");
    }

    private static final int MAX_NESTING_DEPTH = 100;
    private static final int MAX_INTERNABLE_LENGTH = 32;
    // Open-addressing hash cache: O(1) lookup without ConcurrentHashMap overhead.
    // Racy reads/writes are benign — worst case is a cache miss (extra String allocation).
    private static final int CACHE_SIZE = 4096;
    private static final String[] STRING_CACHE = new String[CACHE_SIZE];

    static class BracketsParserContext {
        private int index;
        private final CharSequence text;
        private final int endIndex;

        BracketsParserContext(CharSequence text, int startIndex, int endIndex) {
            this.text = text;
            this.index = startIndex;
            this.endIndex = endIndex;
        }

        int getIndex() { return index; }
        char currentChar() { return text.charAt(index); }
        boolean hasMore() { return index < endIndex; }
        void advance() { index++; }

        boolean canPeekNext() { return index + 1 < endIndex; }
        char peekNextChar() { return text.charAt(index + 1); }

        String substring(int start, int end) {
            if (text instanceof String s) {
                return s.substring(start, end);
            }
            return text.subSequence(start, end).toString();
        }
    }

    /**
     * Parses bracket-delimited text into a node tree.
     *
     * @param text the input text to parse, may be null or empty
     * @return parsed node tree, or empty node if input is null/empty
     */
    public static BracketsNode parseBlock(String text) {
        if (text == null || text.isEmpty()) return new BracketsNode();
        BracketsParserContext context = new BracketsParserContext(text, 0, text.length());
        return parseRecursive(context, 0);
    }

    /**
     * Parses bracket-delimited text from StringBuilder into a node tree.
     *
     * <p>Converts to String once for optimal substring performance during parsing.
     *
     * @param text the input text to parse, may be null or empty
     * @return parsed node tree, or empty node if input is null/empty
     */
    public static BracketsNode parseBlock(StringBuilder text) {
        if (text == null || text.isEmpty()) return new BracketsNode();
        return parseBlock(text.toString());
    }

    /**
     * Parses a substring of bracket-delimited text into a node tree.
     *
     * <p>Extracts the specified range as a String and delegates to the main parser.
     *
     * @param text the input text to parse, may be null or empty
     * @param startIndex the start index (inclusive)
     * @param endIndex the end index (exclusive), or -1 to parse until end
     * @return parsed node tree, or empty node if input is null/empty
     */
    public static BracketsNode parseBlock(StringBuilder text, int startIndex, int endIndex) {
        if (text == null || text.isEmpty()) return new BracketsNode();
        int end = endIndex == -1 ? text.length() : endIndex;
        String s = text.substring(startIndex, end);
        BracketsParserContext context = new BracketsParserContext(s, 0, s.length());
        return parseRecursive(context, 0);
    }

    private static BracketsNode parseRecursive(BracketsParserContext context, int depth) {
        if (depth >= MAX_NESTING_DEPTH) {
            throw new LogParseException("Maximum nesting depth (" + MAX_NESTING_DEPTH + ") exceeded at position " + context.getIndex());
        }

        BracketsNode node = new BracketsNode();

        // Skip till first '{'
        while (context.hasMore() && context.currentChar() != '{') {
            context.advance();
        }

        if (!context.hasMore()) return node;

        context.advance(); // skip '{'

        while (context.hasMore()) {
            char c = context.currentChar();

            if (c == '}') {
                context.advance();
                return node;
            } else if (c == '{') {
                node.addNode(parseRecursive(context, depth + 1));
            } else if (c == '"') {
                node.addNode(new BracketsNode(parseString(context)));
            } else if (c == ',' || Character.isWhitespace(c)) {
                context.advance();
            } else {
                node.addNode(new BracketsNode(parseSimple(context)));
            }
        }

        return node;
    }

    private static String parseString(BracketsParserContext context) {
        int startIndex = context.getIndex();
        context.advance(); // skip opening "
        int contentStart = context.getIndex();

        // Fast path: scan for closing quote without escaped quotes
        while (context.hasMore()) {
            char c = context.currentChar();
            if (c == '"') {
                if (context.canPeekNext() && context.peekNextChar() == '"') {
                    // Escaped quote found — fall back to slow path
                    return parseStringWithEscapes(context, contentStart, startIndex);
                }
                // Simple string, no escapes
                String result = context.substring(contentStart, context.getIndex());
                context.advance(); // skip closing "
                return internShort(result);
            }
            context.advance();
        }
        throw new LogParseException("Unclosed string literal starting at position " + startIndex);
    }

    private static String parseStringWithEscapes(BracketsParserContext context, int contentStart, int startIndex) {
        // Copy already-scanned portion in bulk
        var sb = new StringBuilder(context.getIndex() - contentStart + 64);
        sb.append(context.text, contentStart, context.getIndex());

        // We're at the first escaped quote — process it
        sb.append('"');
        context.advance(); // skip first "
        context.advance(); // skip second "

        while (context.hasMore()) {
            char c = context.currentChar();
            if (c == '"') {
                if (context.canPeekNext() && context.peekNextChar() == '"') {
                    sb.append('"');
                    context.advance();
                    context.advance();
                } else {
                    context.advance();
                    return sb.toString();
                }
            } else {
                sb.append(c);
                context.advance();
            }
        }
        throw new LogParseException("Unclosed string literal starting at position " + startIndex);
    }

    private static String parseSimple(BracketsParserContext context) {
        int start = context.getIndex();
        while (context.hasMore()) {
            char c = context.currentChar();
            if (c == ',' || c == '}' || c == '{' || Character.isWhitespace(c)) {
                break;
            }
            context.advance();
        }
        return internShort(context.substring(start, context.getIndex()));
    }

    private static String internShort(String s) {
        if (s.length() > MAX_INTERNABLE_LENGTH) {
            return s;
        }
        int idx = s.hashCode() & (CACHE_SIZE - 1);
        String cached = STRING_CACHE[idx];
        if (cached != null && cached.equals(s)) {
            return cached;
        }
        STRING_CACHE[idx] = s;
        return s;
    }
}
