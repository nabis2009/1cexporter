package com.onec.log.cli.config;

import org.springframework.stereotype.Component;
import picocli.CommandLine;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.OptionSpec;

import java.util.Locale;

/**
 * Implements the precedence logic for configuration:
 * 1. CLI Arguments (handled natively by Picocli before calling this provider)
 * 2. Environment Variables (ONEC_LOG_...)
 * 3. Configuration File (onec-log-cli.json)
 * 4. Hardcoded Defaults (handled by Picocli if this provider returns null)
 *
 * <p>The key is derived from the option name alone, so the mapping is open-ended: every option a
 * command declares claims an {@code ONEC_LOG_*} name whether or not anyone meant it to. The two
 * options {@code mixinStandardHelpOptions} adds are therefore excluded — {@code ONEC_LOG_VERSION} is
 * a plausible variable to meet in a CI environment, and a value like {@code 2.9.0} is not a boolean,
 * so picocli would reject it during parsing and no command would run. See
 * {@code StandardHelpOptionsDefaultIsolationTest}.
 */
@Component
public class SmartDefaultProvider implements CommandLine.IDefaultValueProvider {

    private final ConfigurationService configurationService;

    public SmartDefaultProvider(ConfigurationService configurationService) {
        this.configurationService = configurationService;
    }

    @Override
    public String defaultValue(ArgSpec argSpec) {
        if (!argSpec.isOption()) {
            return null;
        }

        OptionSpec option = (OptionSpec) argSpec;
        if (option.usageHelp() || option.versionHelp()) {
            return null;
        }

        // Get the longest name and strip dashes (e.g., "--ch-url" -> "ch-url")
        String optionName = stripPrefix(option.longestName());

        // 1. Check Environment Variables
        // Convention: ONEC_LOG_ + UPPER_SNAKE_CASE (e.g., ONEC_LOG_CH_URL)
        String envKey = "ONEC_LOG_" + optionName.replace("-", "_").toUpperCase(Locale.ROOT);
        String envValue = getEnvValue(envKey);
        if (envValue != null) {
            return envValue;
        }

        // 2. Check Configuration File
        // Try exact match (kebab-case: "ch-url")
        String fileValue = configurationService.getValue(optionName);
        if (fileValue != null) {
            return fileValue;
        }
        
        // Try camelCase match (JSON friendly: "chUrl")
        String camelCaseName = toCamelCase(optionName);
        String fileValueCamel = configurationService.getValue(camelCaseName);
        if (fileValueCamel != null) {
            return fileValueCamel;
        }

        // 3. Return null to let Picocli use the value from @Option(defaultValue = "...")
        return null;
    }

    String getEnvValue(String key) {
        return System.getenv(key);
    }

    private String stripPrefix(String name) {
        if (name.startsWith("--")) return name.substring(2);
        if (name.startsWith("-")) return name.substring(1);
        return name;
    }
    
    private String toCamelCase(String s) {
        if (s == null || s.isEmpty()) return s;
        String[] parts = s.split("-");
        if (parts.length == 0) return s;

        StringBuilder sb = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            if (!parts[i].isEmpty()) {
                sb.append(parts[i].substring(0, 1).toUpperCase(Locale.ROOT)).append(parts[i].substring(1));
            }
        }
        return sb.toString();
    }
}
