package com.onec.log.manager;

import com.onec.log.core.StorageType;
import com.onec.log.core.exception.ConfigurationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("removal") // legacy factory under test is intentionally deprecated (8.8.3)
class DefaultStorageFactoryTest {

    private Configuration configuration;

    @BeforeEach
    void setUp() {
        configuration = new Configuration();
    }

    @Test
    void createStorage_elasticsearch_emptyNodes_throwsConfigurationException() {
        configuration.setStorageType(StorageType.ELASTICSEARCH);

        DefaultStorageFactory factory = new DefaultStorageFactory(configuration);

        assertThrows(ConfigurationException.class, () -> factory.createStorage("testDB"));
    }

    @Test
    void createStorage_none_throwsConfigurationException() {
        configuration.setStorageType(StorageType.NONE);

        DefaultStorageFactory factory = new DefaultStorageFactory(configuration);

        ConfigurationException ex = assertThrows(ConfigurationException.class,
                () -> factory.createStorage("testDB"));
        assertTrue(ex.getMessage().contains("NONE"));
    }

    @Test
    void createStorage_pending_throwsConfigurationException() {
        configuration.setStorageType(StorageType.PENDING);

        DefaultStorageFactory factory = new DefaultStorageFactory(configuration);

        ConfigurationException ex = assertThrows(ConfigurationException.class,
                () -> factory.createStorage("testDB"));
        assertTrue(ex.getMessage().contains("PENDING"));
    }

    @ParameterizedTest
    @EnumSource(value = StorageType.class, names = {"OPENSEARCH", "LOGSTASH", "LOKI", "ALLOY", "VICTORIALOGS", "FILE"})
    void createStorage_unsupportedInLegacyMode_throwsConfigurationException(StorageType type) {
        configuration.setStorageType(type);

        DefaultStorageFactory factory = new DefaultStorageFactory(configuration);

        ConfigurationException ex = assertThrows(ConfigurationException.class,
                () -> factory.createStorage("testDB"));
        assertTrue(ex.getMessage().contains("legacy mode"));
    }

    @Test
    void constructor_nullConfiguration_throwsNPE() {
        assertThrows(NullPointerException.class, () -> new DefaultStorageFactory(null));
    }
}
