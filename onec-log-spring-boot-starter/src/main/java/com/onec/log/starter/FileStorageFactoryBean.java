package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.file.FileExportFormat;
import com.onec.log.exporter.file.FileStorage;
import com.onec.log.exporter.file.FileStorageSettings;
import com.onec.log.manager.StorageFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Objects;
import com.onec.log.starter.properties.OnecLogFileProperties;

/**
 * Factory for creating FileStorage instances.
 */
public final class FileStorageFactoryBean implements StorageFactory {

    private static final Logger LOGGER = LoggerFactory.getLogger(FileStorageFactoryBean.class);

    private final OnecLogFileProperties config;

    public FileStorageFactoryBean(OnecLogFileProperties config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
    }

    @Override
    public EventLogWriter createStorage(String databaseName) {
        Objects.requireNonNull(databaseName, "databaseName must not be null");
        if (databaseName.isBlank()) {
            throw new IllegalArgumentException("databaseName must not be blank");
        }

        LOGGER.info("Creating File storage for database '{}'", databaseName);

        FileStorageSettings settings = buildSettings(databaseName);
        Path cursorFilePath = resolveCursorFilePath(databaseName);
        return new FileStorage(settings, cursorFilePath, null);
    }

    FileStorageSettings buildSettings(String databaseName) {
        FileStorageSettings settings = new FileStorageSettings();
        settings.setDatabaseName(databaseName);
        settings.setFormat(FileExportFormat.fromString(config.getFormat()));
        settings.setMaxFileSizeMb(config.getMaxFileSizeMb());
        settings.setRotationEnabled(config.isRotationEnabled());
        settings.setFsync(config.isFsync());
        settings.setOutputDirectory(resolveOutputDirectory());
        return settings;
    }

    private Path resolveOutputDirectory() {
        String dir = config.getOutputDirectory();
        if (dir != null && !dir.isBlank()) {
            return Paths.get(dir);
        }
        return Paths.get(System.getProperty("java.io.tmpdir"), "1cexporter-file");
    }

    private Path resolveCursorFilePath(String databaseName) {
        return StorageNameUtils.resolveCursorFilePath(config.getCursorFilePath(), "file", databaseName);
    }
}
