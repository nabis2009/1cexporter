package com.onec.log.model;

import java.util.*;

/**
 * AST node from 1C binary log parser.
 *
 * <p>Thread-safety: this class is not thread-safe for concurrent writes.
 * It follows a single-writer pattern: the parser builds the tree in one thread,
 * then the converter reads it. If the node must be shared across threads,
 * a happens-before relationship must be established externally
 * (e.g., via thread-safe handoff through a queue or CompletableFuture).
 */
public class BracketsNode implements Iterable<BracketsNode> {
    private final boolean isValueNode;
    private final String text;
    private List<BracketsNode> nodes;
    // Racy single-check idiom: benign race, duplicate wrapper is harmless (cf. String.hashCode())
    private List<BracketsNode> unmodifiableNodes;

    public BracketsNode() {
        this.isValueNode = false;
        this.text = null;
        this.nodes = new ArrayList<>();
    }

    public BracketsNode(String text) {
        this.text = text;
        this.isValueNode = true;
    }

    public boolean isValueNode() {
        return isValueNode;
    }

    public String getText() {
        return text;
    }

    /**
     * Returns an unmodifiable view of the child nodes.
     *
     * <p>The view is cached to avoid repeated wrapper allocations in read-heavy paths.
     * Use {@link #addNode(BracketsNode)} to add children during the build phase.
     *
     * @return unmodifiable list of child nodes
     */
    public List<BracketsNode> getNodes() {
        if (nodes == null) {
            return Collections.emptyList();
        }
        var view = unmodifiableNodes;
        if (view == null) {
            view = Collections.unmodifiableList(nodes);
            unmodifiableNodes = view;
        }
        return view;
    }

    /**
     * Adds a child node during the AST build phase.
     *
     * <p>This method must only be called from the parser thread that builds the AST.
     * After the tree is handed off to consumer threads, no further mutations are allowed.
     *
     * @param child the child node to add; must not be null
     */
    public void addNode(BracketsNode child) {
        if (nodes == null) {
            nodes = new ArrayList<>();
        }
        nodes.add(Objects.requireNonNull(child, "child must not be null"));
        unmodifiableNodes = null;
    }

    public int getCount() {
        return nodes == null ? 0 : nodes.size();
    }

    public BracketsNode get(int index) {
        if (nodes == null) {
            throw new IndexOutOfBoundsException("Index: " + index + ", Size: 0");
        }
        return nodes.get(index);
    }

    public BracketsNode getNode(int... address) {
        BracketsNode currentNode = this;
        for (int index : address) {
            currentNode = currentNode.get(index);
        }
        return currentNode;
    }

    public String asString() {
        return text;
    }

    /** @apiNote Exposed for tests only; part of the {@code asXxx} value-accessor family. */
    public Optional<Short> asShort() {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Short.parseShort(text));
        } catch (NumberFormatException _) {
            return Optional.empty();
        }
    }

    public Optional<Integer> asInt() {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(text));
        } catch (NumberFormatException _) {
            return Optional.empty();
        }
    }

    public Optional<Long> asLong() {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(text));
        } catch (NumberFormatException _) {
            return Optional.empty();
        }
    }

    /** @apiNote Exposed for tests only; part of the {@code asXxx} value-accessor family. */
    public Optional<Double> asDouble() {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Double.parseDouble(text));
        } catch (NumberFormatException _) {
            return Optional.empty();
        }
    }

    /**
     * Parses the text as a boolean value.
     *
     * <p>Recognizes "1" as true, "0" as false, and falls back to
     * {@link Boolean#parseBoolean(String)} for standard boolean strings.
     *
     * @return an optional containing the boolean value, or empty if text is null or blank
     * @apiNote Exposed for tests only; part of the {@code asXxx} value-accessor family.
     */
    public Optional<Boolean> asBoolean() {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        if ("1".equals(text)) {
            return Optional.of(true);
        } else if ("0".equals(text)) {
            return Optional.of(false);
        }
        return Optional.of(Boolean.parseBoolean(text));
    }

    /** @apiNote Exposed for tests only; part of the {@code asXxx} value-accessor family. */
    public Optional<UUID> asUUID() {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(text));
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
    }

    @Override
    public String toString() {
        if (isValueNode) {
            return text;
        } else {
            return "Count = " + getCount();
        }
    }

    @Override
    public Iterator<BracketsNode> iterator() {
        return getNodes().iterator();
    }
}
