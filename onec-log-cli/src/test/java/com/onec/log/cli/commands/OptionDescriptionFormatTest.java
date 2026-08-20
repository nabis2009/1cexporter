package com.onec.log.cli.commands;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.lang.reflect.Field;
import java.util.IllegalFormatException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Guards every option description against the format-string trap: picocli renders descriptions
 * through {@code String.format}, so a literal percent has to be written as {@code %%}.
 *
 * <p>Getting it wrong is easy to miss because picocli does not fail — it logs
 * {@code [picocli WARN] Could not format ...} and falls back to the raw string, which leaves any
 * {@code %n} in that description unresolved and the help text visibly mangled. The warning surfaces
 * only in CI logs, so this test is what turns it into a build failure.
 *
 * <p>Asserted on the <em>annotation</em> values, not on {@code OptionSpec.description()}: the latter
 * is what picocli produces after formatting, and a description that failed to format is returned raw
 * — so both the correct and the broken case arrive here looking identical.
 */
class OptionDescriptionFormatTest {

    @ParameterizedTest(name = "{0}")
    @ValueSource(classes = {ExportCommand.class, StatusCommand.class})
    @DisplayName("Option descriptions are valid format strings")
    void optionDescriptionsAreValidFormatStrings(Class<?> command) {
        for (Field field : command.getDeclaredFields()) {
            Option option = field.getAnnotation(Option.class);
            if (option != null) {
                checkAll(String.join("/", option.names()), option.description());
            }
            Parameters parameters = field.getAnnotation(Parameters.class);
            if (parameters != null) {
                checkAll(field.getName(), parameters.description());
            }
        }
    }

    /** Without this the check could quietly stop detecting anything and still report success. */
    @Test
    @DisplayName("The check itself rejects an unescaped percent")
    void detectorCatchesUnescapedPercent() {
        assertThrows(AssertionError.class,
                () -> checkAll("--fixture", new String[] {"~10-20% higher throughput"}));
        assertDoesNotThrow(
                () -> checkAll("--fixture", new String[] {"~10-20%% higher throughput%n"}));
    }

    private static void checkAll(String argument, String[] descriptions) {
        for (String line : descriptions) {
            try {
                String.format(line);
            } catch (IllegalFormatException e) {
                fail("Description of " + argument + " is not a valid format string — "
                        + "escape a literal percent as '%%': " + line, e);
            }
        }
    }
}
