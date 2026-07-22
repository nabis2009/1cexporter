package com.onec.log.cli.config;

import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.util.ObjectMapperFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.Collections;
import java.util.Map;

/**
 * Loads configuration from an external JSON file (onec-log-cli.json).
 * Designed to be resilient: if the file is missing or malformed, it logs a warning and proceeds with defaults.
 */
@Service
public class ConfigurationService {

    private static final Logger logger = LoggerFactory.getLogger(ConfigurationService.class);
    private static final String CONFIG_ENV_KEY = "ONEC_LOG_CLI_CONFIG";
    private static final String DEFAULT_CONFIG_FILE = "onec-log-cli.json";

    private final Map<String, Object> fileConfig;

    public ConfigurationService() {
        this.fileConfig = loadConfiguration(resolveConfigFileName());
    }

    static String resolveConfigFileName() {
        return resolveConfigFileName(System.getenv());
    }

    static String resolveConfigFileName(Map<String, String> env) {
        return env.getOrDefault(CONFIG_ENV_KEY, DEFAULT_CONFIG_FILE);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadConfiguration(String configFileName) {
        File file = new File(configFileName);
        if (!file.exists()) {
            logger.debug("Config file '{}' not found. Skipping file configuration.", configFileName);
            return Collections.emptyMap();
        }

        try {
            JsonMapper mapper = ObjectMapperFactory.createDefault();
            logger.info("Loading configuration from '{}'", file.getAbsolutePath());
            return mapper.readValue(file, Map.class);
        } catch (Exception e) {
            logger.warn("Failed to parse config file '{}': {}. Proceeding with CLI args and defaults.", configFileName, e.getMessage());
            return Collections.emptyMap();
        }
    }

    public String getValue(String key) {
        Object val = fileConfig.get(key);
        return val != null ? val.toString() : null;
    }
}
