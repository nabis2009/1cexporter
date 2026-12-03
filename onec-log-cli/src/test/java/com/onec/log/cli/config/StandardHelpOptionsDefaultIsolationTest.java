package com.onec.log.cli.config;

import com.onec.log.cli.PicocliTestFactory;
import com.onec.log.cli.commands.ExportCommand;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import picocli.CommandLine.Model.OptionSpec;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Keeps the two options that {@code mixinStandardHelpOptions} adds out of every default this
 * provider serves — the {@code ONEC_LOG_*} mapping and the config file alike.
 *
 * <p>{@link SmartDefaultProvider} derives the key from the option name alone, so every option a
 * command declares is in scope — {@code --help} and {@code --version} included. {@code
 * ONEC_LOG_VERSION} is a plausible variable to meet in a CI environment: it is the exact shape every
 * other variable of this tool has, and nothing in the name says it addresses the CLI's own
 * {@code --version} flag.
 *
 * <p>What that costs depends on the value, and only one of the two is loud:
 *
 * <ul>
 *   <li>{@code ONEC_LOG_VERSION=2.9.0} — the far likelier shape for a variable of that name — is not
 *       a boolean, so picocli rejects it during parsing and the command never runs. That is the case
 *       {@link #versionEnvVarWithAVersionStringDoesNotBreakTheRun()} pins.
 *   <li>{@code ONEC_LOG_VERSION=true} parses, and today it does nothing: picocli raises
 *       {@code isVersionHelpRequested} only when the option is <em>matched on the command line</em>,
 *       never from an applied default. Verified against picocli 4.7.7 — behaviour that is not
 *       documented as a guarantee, which is the second reason to keep these options out of the
 *       mapping rather than to rely on it.
 * </ul>
 *
 * <p>Asserted at the provider, not only through a run: the provider is where the option set is
 * unbounded, so the rule belongs there. A behavioural test states what breaks today; it could not
 * cover the next command to gain {@code mixinStandardHelpOptions}.
 *
 * <p>The exclusion covers the config file as well as the environment: {@code {"version": "true"}} in
 * onec-log-cli.json is the same defect arriving through the other input.
 */
class StandardHelpOptionsDefaultIsolationTest {

    private final ConfigurationService configurationService = mock(ConfigurationService.class);

    /** A provider that sees the given environment and nothing of the real one. */
    private SmartDefaultProvider providerSeeing(Map<String, String> environment) {
        return new SmartDefaultProvider(configurationService) {
            @Override
            String getEnvValue(String key) {
                return environment.get(key);
            }
        };
    }

    @Test
    void versionHelpOptionTakesNoDefaultFromTheEnvironment() {
        SmartDefaultProvider provider = providerSeeing(Map.of("ONEC_LOG_VERSION", "true"));
        OptionSpec version = OptionSpec.builder("--version").versionHelp(true).build();

        assertThat(provider.defaultValue(version))
                .as("ONEC_LOG_VERSION не должен становиться значением versionHelp-опции")
                .isNull();
    }

    @Test
    void usageHelpOptionTakesNoDefaultFromTheEnvironment() {
        SmartDefaultProvider provider = providerSeeing(Map.of("ONEC_LOG_HELP", "true"));
        OptionSpec help = OptionSpec.builder("--help").usageHelp(true).build();

        assertThat(provider.defaultValue(help))
                .as("ONEC_LOG_HELP не должен становиться значением usageHelp-опции")
                .isNull();
    }

    /** The config file reaches the same options through the same method — and is excluded with them. */
    @Test
    void helpOptionsTakeNoDefaultFromTheConfigFile() {
        SmartDefaultProvider provider = providerSeeing(Map.of());
        OptionSpec version = OptionSpec.builder("--version").versionHelp(true).build();

        assertThat(provider.defaultValue(version)).isNull();

        verifyNoInteractions(configurationService);
    }

    /** Without this the exclusion could swallow the whole env path and still look correct. */
    @Test
    void ordinaryOptionStillTakesItsDefaultFromTheEnvironment() {
        SmartDefaultProvider provider = providerSeeing(Map.of("ONEC_LOG_CH_URL", "jdbc:clickhouse://env-host:8123"));
        OptionSpec chUrl = OptionSpec.builder("--ch-url").type(String.class).build();

        assertThat(provider.defaultValue(chUrl))
                .as("отбор не должен задеть обычные опции")
                .isEqualTo("jdbc:clickhouse://env-host:8123");
    }

    @Test
    void versionEnvVarWithAVersionStringDoesNotBreakTheRun() {
        ExportCommand command = new ExportCommand();
        CommandLine cmd = new CommandLine(command, new PicocliTestFactory());
        cmd.setDefaultValueProvider(providerSeeing(Map.of("ONEC_LOG_VERSION", "2.9.0")));
        StringWriter err = new StringWriter();
        cmd.setErr(new PrintWriter(err));

        int exitCode = cmd.execute("payload.txt");

        assertThat(err.toString())
                .as("должно исполниться тело команды, а не разбор --version")
                .doesNotContain("is not a boolean")
                .contains("must have .lgp extension");
        assertThat(exitCode).isEqualTo(1);
    }
}
