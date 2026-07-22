package com.onec.log.cli;

import com.onec.log.cli.config.ConfigurationService;
import com.onec.log.cli.config.SmartDefaultProvider;
import picocli.CommandLine;

import java.util.Objects;

import static org.mockito.Mockito.mock;

public final class PicocliTestFactory implements CommandLine.IFactory {

    private final ConfigurationService configurationService;

    public PicocliTestFactory() {
        this(mock(ConfigurationService.class));
    }

    public PicocliTestFactory(ConfigurationService configurationService) {
        this.configurationService = Objects.requireNonNull(configurationService, "configurationService");
    }

    @Override
    public <K> K create(Class<K> cls) throws Exception {
        if (cls == SmartDefaultProvider.class) {
            return cls.cast(new SmartDefaultProvider(configurationService));
        }
        return CommandLine.defaultFactory().create(cls);
    }
}
