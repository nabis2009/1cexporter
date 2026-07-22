package com.onec.log.parser;

import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.BracketsNode;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class BracketsParserTest {

    @Test
    void shouldParseEventString() {
        String eventString = "{\"20251228130000\",\"R\",{\"0\",\"0\"},1,1,1,0,1,\"I\",\"Test Event Comment\",0,{},\"\",0,0,0,0}";

        BracketsNode node = BracketsParser.parseBlock(eventString);

        assertThat(node.getCount()).isGreaterThan(1);
        assertThat(node.get(0).asString()).isEqualTo("20251228130000");
        assertThat(node.get(1).asString()).isEqualTo("R");
        assertThat(node.get(2).getCount()).isEqualTo(2);
    }

    @Test
    void shouldThrowOnUnclosedStringLiteral() {
        String input = "{\"unclosed string";

        assertThatExceptionOfType(LogParseException.class)
            .isThrownBy(() -> BracketsParser.parseBlock(input))
            .withMessageContaining("Unclosed string literal");
    }

    @Test
    void shouldThrowOnExcessiveNestingDepth() {
        String input = "{".repeat(101) + "}".repeat(101);

        assertThatExceptionOfType(LogParseException.class)
            .isThrownBy(() -> BracketsParser.parseBlock(input))
            .withMessageContaining("Maximum nesting depth");
    }
}
