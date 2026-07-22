package com.onec.log.cli.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ConfigurationService")
class ConfigurationServiceTest {

    @Test
    @DisplayName("should use env var when ONEC_LOG_CLI_CONFIG is set")
    void shouldUseEnvVarWhenPresent() {
        var env = Map.of("ONEC_LOG_CLI_CONFIG", "/custom/path.json");

        assertThat(ConfigurationService.resolveConfigFileName(env))
                .isEqualTo("/custom/path.json");
    }

    @Test
    @DisplayName("should use default filename when env var is absent")
    void shouldUseDefaultWhenEnvVarAbsent() {
        assertThat(ConfigurationService.resolveConfigFileName(Map.of()))
                .isEqualTo("onec-log-cli.json");
    }

    @Test
    @DisplayName("should use default filename when env map has unrelated keys")
    void shouldUseDefaultWhenUnrelatedKeys() {
        var env = Map.of("OTHER_VAR", "value");

        assertThat(ConfigurationService.resolveConfigFileName(env))
                .isEqualTo("onec-log-cli.json");
    }
}
