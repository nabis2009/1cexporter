package com.onec.log.cli.commands;

import com.onec.log.cli.PicocliTestFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("StatusCommand Tests")
class StatusCommandTest {

    @Test
    @DisplayName("should return zero exit code on success")
    void shouldReturnZeroExitCode() {
        StatusCommand statusCommand = new StatusCommand();
        CommandLine cmd = new CommandLine(statusCommand, new PicocliTestFactory());
        StringWriter sw = new StringWriter();
        cmd.setOut(new PrintWriter(sw));

        int exitCode = cmd.execute();

        assertThat(exitCode).isZero();
    }

    @Test
    @DisplayName("should print operational status to stdout")
    void shouldPrintOperationalStatus() {
        StatusCommand statusCommand = new StatusCommand();
        CommandLine cmd = new CommandLine(statusCommand, new PicocliTestFactory());
        StringWriter sw = new StringWriter();
        cmd.setOut(new PrintWriter(sw));

        cmd.execute();

        assertThat(sw.toString()).contains("OPERATIONAL");
    }

    @Test
    @DisplayName("should print version information to stdout")
    void shouldPrintVersionInformation() {
        StatusCommand statusCommand = new StatusCommand();
        CommandLine cmd = new CommandLine(statusCommand, new PicocliTestFactory());
        StringWriter sw = new StringWriter();
        cmd.setOut(new PrintWriter(sw));

        cmd.execute();

        assertThat(sw.toString()).contains("Version");
    }

    @Test
    @DisplayName("should support help option")
    void shouldSupportHelpOption() {
        StatusCommand statusCommand = new StatusCommand();
        CommandLine cmd = new CommandLine(statusCommand, new PicocliTestFactory());
        int exitCode = cmd.execute("--help");

        assertThat(exitCode).isZero();
    }
}
