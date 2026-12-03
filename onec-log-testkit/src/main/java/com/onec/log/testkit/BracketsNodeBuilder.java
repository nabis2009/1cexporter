package com.onec.log.testkit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * A builder for creating bracket-based hierarchical data structures used in 1C logs.
 * Provides a fluent API for constructing nested nodes and serializing them to string format.
 */
public final class BracketsNodeBuilder {

    private final List<Object> children = new ArrayList<>();

    private BracketsNodeBuilder() {
    }

    /**
     * Creates a new root builder.
     * @return A new BracketsNodeBuilder instance.
     */
    public static BracketsNodeBuilder root() {
        return new BracketsNodeBuilder();
    }

    /**
     * Adds a string value to the current node.
     * The value will be quoted.
     * @param value The string value.
     * @return This builder.
     */
    public BracketsNodeBuilder add(String value) {
        children.add(value == null ? "" : "\"" + escape(value) + "\"");
        return this;
    }

    /**
     * Adds a raw unquoted token (date, status code, hex value, severity, etc.) to the current node.
     * Matches real 1C {@code .lgp} encoding for non-string scalar fields.
     * @param value The unquoted token value, or {@code null} for an empty slot.
     * @return This builder.
     */
    public BracketsNodeBuilder addUnquoted(String value) {
        children.add(value == null ? "" : value);
        return this;
    }

    /**
     * Adds a generic object value (number, boolean, etc.) to the current node.
     * The value's toString() will be used without quotes. Null values are converted to empty string.
     * @param value The value.
     * @return This builder.
     */
    public BracketsNodeBuilder add(Object value) {
        children.add(value == null ? "" : value);
        return this;
    }

    /**
     * Adds a nested node structure.
     * @param builderConsumer A consumer to configure the nested builder.
     * @return This builder.
     */
    public BracketsNodeBuilder addNode(Consumer<BracketsNodeBuilder> builderConsumer) {
        BracketsNodeBuilder nested = new BracketsNodeBuilder();
        builderConsumer.accept(nested);
        children.add(nested);
        return this;
    }

    /**
     * Builds the string representation of the node structure.
     * @return The 1C log format string (e.g., "{val1,val2,{nested}}").
     */
    public String build() {
        return "{" + children.stream()
                .map(item -> switch (item) {
                    case BracketsNodeBuilder builder -> builder.build();
                    default -> String.valueOf(item);
                })
                .collect(Collectors.joining(",")) + "}";
    }

    private String escape(String raw) {
        StringBuilder result = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"') {
                result.append("\"\"");
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }
}
