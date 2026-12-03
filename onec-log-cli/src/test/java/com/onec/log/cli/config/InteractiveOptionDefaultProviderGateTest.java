package com.onec.log.cli.config;

import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gate for the {@code interactive = true} migration of the secret options.
 *
 * <p>The question this answers before eleven options are rewritten: does an
 * {@code IDefaultValueProvider} still feed an <em>interactive</em> option when the option is absent
 * from the command line? That path is {@code ONEC_LOG_*}, i.e. every existing CI and cron
 * invocation. If it did not work, the migration would break exactly the users it tells to move to
 * environment variables.
 *
 * <p>The probe declares {@code String}, the type the shipped options use. A {@code char[]} field
 * works the same way here, but pinning a signature the production code does not have would leave the
 * shipped one unverified.
 *
 * <p>Also pins {@code arity = "0..1"}: without it an interactive option refuses a value on the
 * command line at all, and every batch script breaks.
 */
class InteractiveOptionDefaultProviderGateTest {

    @Command(name = "probe")
    static class ProbeCommand implements Runnable {
        @Option(names = "--es-password", arity = "0..1", interactive = true)
        String password;

        @Option(names = "--other")
        String other;

        @Override
        public void run() {
            // nothing: the test inspects the bound fields
        }
    }

    private static CommandLine commandLine(ProbeCommand cmd, String secret) {
        return new CommandLine(cmd).setDefaultValueProvider(argSpec -> {
            if (argSpec.isOption() && ((CommandLine.Model.OptionSpec) argSpec).longestName().equals("--es-password")) {
                return secret;
            }
            return null;
        });
    }

    @Test
    void defaultValueProviderFeedsAnAbsentInteractiveOption() {
        ProbeCommand cmd = new ProbeCommand();

        commandLine(cmd, "from-env").execute();

        assertThat(cmd.password)
                .as("значение из провайдера должно дойти до interactive-опции")
                .isEqualTo("from-env");
    }

    @Test
    void explicitValueOnCommandLineWins() {
        ProbeCommand cmd = new ProbeCommand();

        commandLine(cmd, "from-env").execute("--es-password", "from-cli");

        assertThat(cmd.password).isEqualTo("from-cli");
    }

    // "Option present, value omitted" is not exercised here: picocli then reads the console, and under
    // surefire System.in is an open pipe that never delivers a line, so the test hangs until the build
    // times out. That case is covered in ExportCommandNegativeTest, which closes System.in first — and
    // the behaviour it pins is that the empty value picocli produces is rejected rather than used.
}
