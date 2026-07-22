package com.onec.log.cli.commands;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("LogCliCommand Tests")
class LogCliCommandTest {

    @Test
    @DisplayName("should return zero when called directly")
    void shouldReturnZeroWhenCalledDirectly() {
        LogCliCommand logCliCommand = new LogCliCommand();
        int result = logCliCommand.call();
        assertThat(result).isZero();
    }
}
