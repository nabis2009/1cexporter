package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.file.FileStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.onec.log.starter.properties.OnecLogFileProperties;

class FileStorageFactoryBeanTest {

    @TempDir
    Path tempDir;

    @Test
    void constructorWithNullConfigThrowsException() {
        assertThatThrownBy(() -> new FileStorageFactoryBean(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("config must not be null");
    }

    @Test
    void createStorageWithNullDatabaseNameThrowsException() {
        OnecLogFileProperties config = createConfig();
        FileStorageFactoryBean factory = new FileStorageFactoryBean(config);

        assertThatThrownBy(() -> factory.createStorage(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("databaseName must not be null");
    }

    @Test
    void createStorageWithBlankDatabaseNameThrowsException() {
        OnecLogFileProperties config = createConfig();
        FileStorageFactoryBean factory = new FileStorageFactoryBean(config);

        assertThatThrownBy(() -> factory.createStorage(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("databaseName must not be blank");
    }

    @Test
    void createStorageReturnsFileStorageInstance() throws Exception {
        OnecLogFileProperties config = createConfig();
        FileStorageFactoryBean factory = new FileStorageFactoryBean(config);

        try (EventLogWriter storage = factory.createStorage("testdb")) {
            assertThat(storage).isInstanceOf(FileStorage.class);
        }
    }

    @Test
    void createStorageWithDefaultOutputDirectory() throws Exception {
        OnecLogFileProperties config = new OnecLogFileProperties();
        config.setFormat("json");
        config.setMaxFileSizeMb(50);
        config.setRotationEnabled(true);

        FileStorageFactoryBean factory = new FileStorageFactoryBean(config);

        try (EventLogWriter storage = factory.createStorage("defaultdir")) {
            assertThat(storage).isInstanceOf(FileStorage.class);
        }
    }

    @Test
    void createStorageWithCsvFormat() throws Exception {
        OnecLogFileProperties config = createConfig();
        config.setFormat("csv");
        FileStorageFactoryBean factory = new FileStorageFactoryBean(config);

        try (EventLogWriter storage = factory.createStorage("csvdb")) {
            assertThat(storage).isInstanceOf(FileStorage.class);
        }
    }

    private OnecLogFileProperties createConfig() {
        OnecLogFileProperties config = new OnecLogFileProperties();
        config.setOutputDirectory(tempDir.toString());
        config.setFormat("json");
        config.setMaxFileSizeMb(100);
        config.setRotationEnabled(true);
        return config;
    }
}
