package com.onec.log.converter;

import com.onec.log.model.BracketsNode;

final class TestDataFactory {

    private TestDataFactory() {}

    static BracketsNode createDeeplyNestedStructure(int depth) {
        if (depth == 0) {
            BracketsNode leaf = new BracketsNode();
            leaf.addNode(new BracketsNode("S"));
            leaf.addNode(new BracketsNode("DeepValue"));
            return leaf;
        }

        BracketsNode parent = new BracketsNode();
        parent.addNode(new BracketsNode("P"));

        BracketsNode container = new BracketsNode();
        container.addNode(new BracketsNode("1"));
        container.addNode(createDeeplyNestedStructure(depth - 1));

        parent.addNode(container);
        return parent;
    }
}
