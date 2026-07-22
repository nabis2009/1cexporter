package com.onec.log.manager;

import com.onec.log.core.StorageType;
import com.onec.log.core.exception.ConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class ConfigurationLoaderTest {

    @TempDir
    Path tempDir;

    @Test
    void loadFromFile_validYaml_returnsConfiguration() throws IOException {
        Path configFile = tempDir.resolve("config.yaml");
        Files.writeString(configFile, """
                storageType: CLICKHOUSE
                portion: 5000
                writingMaxDop: 2
                collectedFactor: 3
                loadArchive: true
                readingTimeout: 5
                timeZone: UTC
                clickHouseConnectionString: "jdbc:clickhouse://localhost:8123"
                """);

        Configuration config = ConfigurationLoader.loadFromFile(configFile);

        assertEquals(StorageType.CLICKHOUSE, config.getStorageType());
        assertEquals(5000, config.getPortion());
        assertEquals(2, config.getWritingMaxDop());
        assertEquals(3, config.getCollectedFactor());
        assertTrue(config.isLoadArchive());
        assertEquals(5, config.getReadingTimeout());
        assertEquals("UTC", config.getTimeZone());
        assertEquals("jdbc:clickhouse://localhost:8123", config.getClickHouseConnectionString());
    }

    @Test
    void loadFromFile_minimalYaml_returnsDefaults() throws IOException {
        Path configFile = tempDir.resolve("config.yaml");
        Files.writeString(configFile, "storageType: NONE\n");

        Configuration config = ConfigurationLoader.loadFromFile(configFile);

        assertEquals(StorageType.NONE, config.getStorageType());
        assertEquals(1000, config.getPortion());
        assertEquals(1, config.getWritingMaxDop());
        assertEquals(2, config.getCollectedFactor());
        assertFalse(config.isLoadArchive());
    }

    @Test
    void loadFromFile_withClstFolders_parsesCorrectly() throws IOException {
        Path configFile = tempDir.resolve("config.yaml");
        Files.writeString(configFile, """
                storageType: CLICKHOUSE
                clstFolders:
                  - folder: /opt/1c/cluster
                    templates:
                      - mask: ".*"
                        template: "[IBNAME]"
                  - folder: /opt/1c/cluster2
                    templates:
                      - mask: "prod_.*"
                        template: "prod_[IBNAME]"
                """);

        Configuration config = ConfigurationLoader.loadFromFile(configFile);

        assertNotNull(config.getClstFolders());
        assertEquals(2, config.getClstFolders().size());
        assertEquals("/opt/1c/cluster", config.getClstFolders().get(0).getFolder());
        assertEquals(1, config.getClstFolders().get(0).getTemplates().size());
        assertEquals(".*", config.getClstFolders().get(0).getTemplates().get(0).getMask());
        assertEquals("[IBNAME]", config.getClstFolders().get(0).getTemplates().get(0).getTemplate());
        assertEquals("/opt/1c/cluster2", config.getClstFolders().get(1).getFolder());
    }

    @Test
    void loadFromFile_nonExistentFile_throwsConfigurationException() {
        Path missingFile = tempDir.resolve("missing.yaml");

        assertThrows(ConfigurationException.class, () -> ConfigurationLoader.loadFromFile(missingFile));
    }

    @Test
    void loadFromFile_invalidYaml_throwsConfigurationException() throws IOException {
        Path configFile = tempDir.resolve("config.yaml");
        Files.writeString(configFile, "{{{{invalid yaml");

        assertThrows(ConfigurationException.class, () -> ConfigurationLoader.loadFromFile(configFile));
    }

    @Test
    void loadFromFile_emptyFile_throwsConfigurationException() throws IOException {
        Path configFile = tempDir.resolve("config.yaml");
        Files.writeString(configFile, "");

        assertThrows(ConfigurationException.class, () -> ConfigurationLoader.loadFromFile(configFile));
    }

    @Test
    void loadFromFile_withSkipEventsBeforeDate_parsesInstant() throws IOException {
        Path configFile = tempDir.resolve("config.yaml");
        Files.writeString(configFile, """
                storageType: CLICKHOUSE
                skipEventsBeforeDate: "2024-01-15T10:00:00Z"
                """);

        Configuration config = ConfigurationLoader.loadFromFile(configFile);

        assertEquals(Instant.parse("2024-01-15T10:00:00Z"), config.getSkipEventsBeforeDate());
    }

    @Test
    void loadFromFile_withRetrySettings_parsesCorrectly() throws IOException {
        Path configFile = tempDir.resolve("config.yaml");
        Files.writeString(configFile, """
                storageType: CLICKHOUSE
                retryAttempts: 5
                retryBaseDelayMs: 2000
                shutdownGracefulTimeoutSec: 60
                shutdownForceTimeoutSec: 10
                restartDelaySec: 15
                """);

        Configuration config = ConfigurationLoader.loadFromFile(configFile);

        assertEquals(5, config.getRetryAttempts());
        assertEquals(2000, config.getRetryBaseDelayMs());
        assertEquals(60, config.getShutdownGracefulTimeoutSec());
        assertEquals(10, config.getShutdownForceTimeoutSec());
        assertEquals(15, config.getRestartDelaySec());
    }
}
