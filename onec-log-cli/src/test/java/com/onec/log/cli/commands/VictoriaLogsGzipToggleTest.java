package com.onec.log.cli.commands;

import com.onec.log.cli.PicocliTestFactory;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import picocli.CommandLine.Model.OptionSpec;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins that VictoriaLogs GZIP compression can be switched from the command line, in both directions.
 *
 * <p>{@code --vl-gzip} shipped as a bare boolean flag with {@code defaultValue = "true"}. A picocli
 * flag of arity 0 does not assign a value, it <em>flips</em> the current one — so the option did the
 * opposite of what its name says: omitting it left compression on, and passing {@code --vl-gzip}
 * turned it off, silently. Measured against the shipped declaration, two of the cases below are the
 * ones that were broken: the bare flag meant "off", and the space-separated {@code --vl-gzip false}
 * was rejected as an unmatched argument. The attached {@code --vl-gzip=false} already worked — it is
 * pinned here because it is now the form the help text recommends.
 *
 * <p>{@code arity = "0..1"} with {@code fallbackValue = "true"} was chosen over {@code negatable =
 * true}: picocli derives a negatable option's value from its default the same flipping way, so with
 * a default of {@code true} the pair comes out backwards — {@code --no-vl-gzip} would enable
 * compression. Keeping the option's <em>name</em> also keeps {@code ONEC_LOG_VL_GZIP} pointing at it,
 * which a rename to {@code --no-vl-gzip} would have silently broken for anyone already using the
 * environment escape hatch.
 *
 * <p>Read through {@code OptionSpec.getValue()}: that is the bound value {@code ExportCommand} hands
 * to {@code StorageWriterFactory}.
 */
class VictoriaLogsGzipToggleTest {

    private static CommandLine parse(String... args) {
        CommandLine cmd = new CommandLine(new ExportCommand(), new PicocliTestFactory());
        cmd.parseArgs(args);
        return cmd;
    }

    private static boolean gzip(CommandLine cmd) {
        return (Boolean) cmd.getCommandSpec().findOption("--vl-gzip").getValue();
    }

    @Test
    void compressionIsOnWhenTheFlagIsAbsent() {
        assertThat(gzip(parse("payload.lgp")))
                .as("умолчание не меняется: сжатие включено")
                .isTrue();
    }

    @Test
    void compressionIsOffWithAnAttachedFalse() {
        assertThat(gzip(parse("payload.lgp", "--vl-gzip=false")))
                .as("сжатие должно отключаться с командной строки")
                .isFalse();
    }

    @Test
    void compressionIsOffWithASeparateFalse() {
        assertThat(gzip(parse("payload.lgp", "--vl-gzip", "false")))
                .as("форма с пробелом должна работать так же, как с '='")
                .isFalse();
    }

    /**
     * The bare flag keeps working and now means what it says. It must not swallow the positional:
     * picocli falls back only because {@code payload.lgp} does not parse as a boolean, so this is
     * the case that would regress if {@code fallbackValue} were dropped.
     */
    @Test
    void bareFlagMeansOnAndLeavesThePositionalAlone() {
        CommandLine cmd = parse("--vl-gzip", "payload.lgp");

        assertThat(gzip(cmd))
                .as("голый --vl-gzip должен включать сжатие, а не выключать")
                .isTrue();
        assertThat(cmd.getParseResult().matchedPositionalValue(0, (Path) null))
                .as("путь к логу не должен быть съеден как значение флага")
                .isEqualTo(Path.of("payload.lgp"));
    }

    /** The pre-existing escape hatch: ONEC_LOG_VL_GZIP=false reaches the option through the provider. */
    @Test
    void aDefaultValueProviderCanStillTurnCompressionOff() {
        CommandLine cmd = new CommandLine(new ExportCommand(), new PicocliTestFactory());
        cmd.setDefaultValueProvider(argSpec -> argSpec.isOption()
                && "--vl-gzip".equals(((OptionSpec) argSpec).longestName()) ? "false" : null);

        cmd.parseArgs("payload.lgp");

        assertThat(gzip(cmd))
                .as("путь ONEC_LOG_VL_GZIP=false обязан пережить смену arity")
                .isFalse();
    }
}
