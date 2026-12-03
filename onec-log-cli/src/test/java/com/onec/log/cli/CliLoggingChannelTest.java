package com.onec.log.cli;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.ConsoleAppender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the one thing {@code logback.xml} exists for: CLI logs go to stderr.
 *
 * <p>stdout is the data channel — {@code export … --format json | jq} reads it. Without this file
 * logback falls back to its own default, a {@code ConsoleAppender} on {@code System.out}, and the
 * first line the pipe receives is a log line rather than JSON. Asserting on captured streams cannot
 * catch that: an appender resolves its target once, at configuration time, so it holds the real
 * stream and ignores a later {@code System.setOut}. The configuration itself is therefore what the
 * test has to look at.
 */
@DisplayName("CLI logging channel")
class CliLoggingChannelTest {

    @Test
    @DisplayName("every console appender writes to System.err")
    void consoleAppendersTargetStderr() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        ch.qos.logback.classic.Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);

        List<ConsoleAppender<?>> consoleAppenders = new ArrayList<>();
        root.iteratorForAppenders().forEachRemaining(appender -> {
            if (appender instanceof ConsoleAppender<?> console) {
                consoleAppenders.add(console);
            }
        });

        assertThat(consoleAppenders)
                .as("logback.xml must be on the classpath and configure a console appender")
                .isNotEmpty();
        assertThat(consoleAppenders)
                .allSatisfy(console -> assertThat(console.getTarget()).isEqualTo("System.err"));
    }
}
