package com.onec.log.testkit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("BracketsNodeBuilder")
class BracketsNodeBuilderTest {

    @Nested
    @DisplayName("build")
    class BuildTest {

        @Test
        @DisplayName("should produce empty braces for empty builder")
        void shouldProduceEmptyBraces() {
            String result = BracketsNodeBuilder.root().build();
            assertEquals("{}", result);
        }

        @Test
        @DisplayName("should produce single string value")
        void shouldProduceSingleStringValue() {
            String result = BracketsNodeBuilder.root().add("hello").build();
            assertEquals("{\"hello\"}", result);
        }

        @Test
        @DisplayName("should produce unquoted token with addUnquoted")
        void shouldProduceUnquotedToken() {
            String result = BracketsNodeBuilder.root()
                    .addUnquoted("20240115100000")
                    .addUnquoted("N")
                    .addUnquoted(null)
                    .build();
            assertEquals("{20240115100000,N,}", result);
        }

        @Test
        @DisplayName("should produce single integer value")
        void shouldProduceSingleIntegerValue() {
            String result = BracketsNodeBuilder.root().add(42).build();
            assertEquals("{42}", result);
        }

        @Test
        @DisplayName("should produce multiple values")
        void shouldProduceMultipleValues() {
            String result = BracketsNodeBuilder.root()
                    .add("name")
                    .add(1)
                    .add(true)
                    .build();
            assertEquals("{\"name\",1,true}", result);
        }

        @Test
        @DisplayName("should handle nested nodes")
        void shouldHandleNestedNodes() {
            String result = BracketsNodeBuilder.root()
                    .add(1)
                    .addNode(nested -> nested.add("inner").add(2))
                    .add(3)
                    .build();
            assertEquals("{1,{\"inner\",2},3}", result);
        }

        @Test
        @DisplayName("should handle deeply nested nodes")
        void shouldHandleDeeplyNestedNodes() {
            String result = BracketsNodeBuilder.root()
                    .addNode(a -> a.addNode(b -> b.add("deep")))
                    .build();
            assertEquals("{{{\"deep\"}}}", result);
        }

        @Test
        @DisplayName("should handle empty nested node")
        void shouldHandleEmptyNestedNode() {
            String result = BracketsNodeBuilder.root()
                    .add(1)
                    .addNode(b -> {})
                    .add(2)
                    .build();
            assertEquals("{1,{},2}", result);
        }
    }

    @Nested
    @DisplayName("escape")
    class EscapeTest {

        @Test
        @DisplayName("should escape double quotes in string values")
        void shouldEscapeDoubleQuotes() {
            String result = BracketsNodeBuilder.root().add("say \"hello\"").build();
            assertEquals("{\"say \"\"hello\"\"\"}", result);
        }

        @Test
        @DisplayName("should handle string without special characters")
        void shouldHandleStringWithoutSpecialChars() {
            String result = BracketsNodeBuilder.root().add("plain").build();
            assertEquals("{\"plain\"}", result);
        }
    }

    @Nested
    @DisplayName("null handling")
    class NullHandlingTest {

        @Test
        @DisplayName("should convert null string to empty unquoted value")
        void shouldConvertNullStringToEmpty() {
            String result = BracketsNodeBuilder.root().add((String) null).add(1).build();
            assertEquals("{,1}", result);
        }

        @Test
        @DisplayName("should convert null object to empty string")
        void shouldConvertNullObjectToEmptyString() {
            String result = BracketsNodeBuilder.root().add((Object) null).add(1).build();
            assertEquals("{,1}", result);
        }
    }
}
