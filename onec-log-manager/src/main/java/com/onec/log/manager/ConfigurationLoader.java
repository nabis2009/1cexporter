package com.onec.log.manager;

import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.onec.log.core.exception.ConfigurationException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ConfigurationLoader {

    private static final String[] CONFIG_FILE_NAMES = {
            "config.yaml",
            "config.yml",
            "application.yaml",
            "application.yml"
    };

    private static final String CONFIG_ENV_VAR = "ONEC_LOG_CONFIG";

    private ConfigurationLoader() {
    }

    public static Configuration load() {
        String envConfigPath = System.getenv(CONFIG_ENV_VAR);
        if (envConfigPath != null && !envConfigPath.isEmpty()) {
            return loadFromFile(Path.of(envConfigPath));
        }

        String propertyConfigPath = System.getProperty("onec.log.config");
        if (propertyConfigPath != null && !propertyConfigPath.isEmpty()) {
            return loadFromFile(Path.of(propertyConfigPath));
        }

        for (String fileName : CONFIG_FILE_NAMES) {
            Path configPath = Path.of(fileName);
            if (Files.exists(configPath)) {
                return loadFromFile(configPath);
            }
        }

        throw new ConfigurationException(
                "Configuration file not found. Expected one of: " + String.join(", ", CONFIG_FILE_NAMES) +
                ", or set " + CONFIG_ENV_VAR + " environment variable, or -Donec.log.config system property");
    }

    public static Configuration loadFromFile(Path path) {
        if (!Files.exists(path)) {
            throw new ConfigurationException("Configuration file not found: " + path);
        }

        YAMLMapper mapper = new YAMLMapper();

        try (InputStream is = Files.newInputStream(path)) {
            Configuration config = mapper.readValue(is, Configuration.class);
            if (config == null) {
                throw new ConfigurationException("Configuration file is empty: " + path);
            }
            return config;
        } catch (IOException | JacksonException e) {
            throw new ConfigurationException("Failed to load configuration from " + path + ": " + e.getMessage(), e);
        }
    }
}
