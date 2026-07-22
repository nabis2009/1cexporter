package com.onec.log.cli.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import picocli.CommandLine.Model.OptionSpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SmartDefaultProviderTest {

    @Mock
    private ConfigurationService configurationService;

    @Test
    void shouldReturnNullWhenNoValueFound() {
        SmartDefaultProvider provider = new SmartDefaultProvider(configurationService);
        OptionSpec option = mock(OptionSpec.class);
        when(option.isOption()).thenReturn(true);
        when(option.longestName()).thenReturn("--unknown-option");

        assertThat(provider.defaultValue(option)).isNull();
    }

    @Test
    void shouldReturnFromFileIfFound() {
        SmartDefaultProvider provider = new SmartDefaultProvider(configurationService);
        OptionSpec option = mock(OptionSpec.class);
        when(option.isOption()).thenReturn(true);
        when(option.longestName()).thenReturn("--ch-url");
        when(configurationService.getValue("ch-url")).thenReturn("jdbc:clickhouse://localhost:8123");

        assertThat(provider.defaultValue(option)).isEqualTo("jdbc:clickhouse://localhost:8123");
    }

    @Test
    void shouldReturnFromFileWithCamelCaseIfFound() {
        SmartDefaultProvider provider = new SmartDefaultProvider(configurationService);
        OptionSpec option = mock(OptionSpec.class);
        when(option.isOption()).thenReturn(true);
        when(option.longestName()).thenReturn("--ch-url");
        when(configurationService.getValue("ch-url")).thenReturn(null);
        when(configurationService.getValue("chUrl")).thenReturn("jdbc:clickhouse://remote:8123");

        assertThat(provider.defaultValue(option)).isEqualTo("jdbc:clickhouse://remote:8123");
    }

    @Test
    void shouldReturnNullForNonOptionArgSpec() {
        SmartDefaultProvider provider = new SmartDefaultProvider(configurationService);
        OptionSpec option = mock(OptionSpec.class);
        when(option.isOption()).thenReturn(false);

        assertThat(provider.defaultValue(option)).isNull();
    }

    @Test
    void shouldReturnFromEnvVarWhenSet() {
        SmartDefaultProvider provider = spy(new SmartDefaultProvider(configurationService));
        OptionSpec option = mock(OptionSpec.class);
        when(option.isOption()).thenReturn(true);
        when(option.longestName()).thenReturn("--ch-url");
        doReturn("jdbc:clickhouse://env-host:8123").when(provider).getEnvValue("ONEC_LOG_CH_URL");

        assertThat(provider.defaultValue(option)).isEqualTo("jdbc:clickhouse://env-host:8123");
    }

    @Test
    void shouldPreferEnvVarOverFileConfig() {
        SmartDefaultProvider provider = spy(new SmartDefaultProvider(configurationService));
        OptionSpec option = mock(OptionSpec.class);
        when(option.isOption()).thenReturn(true);
        when(option.longestName()).thenReturn("--ch-url");
        doReturn("jdbc:clickhouse://env-host:8123").when(provider).getEnvValue("ONEC_LOG_CH_URL");

        assertThat(provider.defaultValue(option)).isEqualTo("jdbc:clickhouse://env-host:8123");
        verify(configurationService, never()).getValue("ch-url");
    }

    @Test
    void shouldConvertKebabCaseToUpperSnakeCaseForEnvKey() {
        SmartDefaultProvider provider = spy(new SmartDefaultProvider(configurationService));
        OptionSpec option = mock(OptionSpec.class);
        when(option.isOption()).thenReturn(true);
        when(option.longestName()).thenReturn("--es-hosts");
        doReturn("http://es:9200").when(provider).getEnvValue("ONEC_LOG_ES_HOSTS");

        assertThat(provider.defaultValue(option)).isEqualTo("http://es:9200");
    }

    @Test
    void shouldStripSingleDashPrefix() {
        SmartDefaultProvider provider = spy(new SmartDefaultProvider(configurationService));
        OptionSpec option = mock(OptionSpec.class);
        when(option.isOption()).thenReturn(true);
        when(option.longestName()).thenReturn("-f");
        doReturn("csv").when(provider).getEnvValue("ONEC_LOG_F");

        assertThat(provider.defaultValue(option)).isEqualTo("csv");
    }
}
