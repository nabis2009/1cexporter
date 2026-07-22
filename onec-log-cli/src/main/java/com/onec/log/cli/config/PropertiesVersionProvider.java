package com.onec.log.cli.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import picocli.CommandLine;

@Component
public class PropertiesVersionProvider implements CommandLine.IVersionProvider {

    @Value("${info.app.version:DEV}")
    private String version;

    @Override
    public String[] getVersion() {
        if (version == null || version.startsWith("@")) {
            return new String[]{"DEV"};
        }
        return new String[]{version};
    }
}
