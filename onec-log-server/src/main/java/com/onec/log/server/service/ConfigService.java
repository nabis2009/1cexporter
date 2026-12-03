package com.onec.log.server.service;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import ch.qos.logback.core.util.FileSize;
import com.onec.log.manager.ClstFolder;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ConfigDto;
import com.onec.log.starter.OnecLogProperties;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import com.onec.log.starter.properties.OnecLogSpillProperties;

/**
 * Service for managing application configuration with file-based persistence.
 *
 * <p>Configuration is persisted to a JSON file using atomic writes (temp file + move)
 * and protected by a {@link ReadWriteLock}. On startup, the service loads persisted
 * configuration and applies it on top of Spring Boot defaults from {@link OnecLogProperties}.
 */
@Service
public class ConfigService {

    private static final Logger log = LoggerFactory.getLogger(ConfigService.class);

    static final String FILE_APPENDER_NAME = "ONEC_FILE";

    private static final String FILE_LOG_PATTERN =
            "%d{yyyy-MM-dd HH:mm:ss.SSS} [%thread] %-5level " +
            "%replace([%X{exporterId}/%X{databaseName}/%X{storageType}/%X{lgpFile}/%X{phase}])" +
            "{'\\[////\\]', ''} %logger{36} - %msg%n";

    public static final Set<String> ALLOWED_LOGGERS = Set.of(
            "com.onec.log",
            "com.onec.log.exporter",
            "com.onec.log.parser",
            "com.onec.log.manager"
    );

    private final Configuration configuration;
    private final LoggingSystem loggingSystem;
    private final Optional<ExportersManager> exportersManager;
    private final @Nullable ApplicationEventPublisher eventPublisher;
    private final OnecLogSpillProperties spillConfig;
    private final Path configFile;
    private final JsonMapper objectMapper;
    private final ReadWriteLock fileLock = new ReentrantReadWriteLock();

    public ConfigService(OnecLogProperties properties, Configuration configuration, LoggingSystem loggingSystem) {
        this(properties, configuration, loggingSystem, Optional.empty(), null);
    }

    public ConfigService(OnecLogProperties properties, Configuration configuration,
                         LoggingSystem loggingSystem, Optional<ExportersManager> exportersManager) {
        this(properties, configuration, loggingSystem, exportersManager, null);
    }

    @Autowired
    public ConfigService(OnecLogProperties properties, Configuration configuration,
                         LoggingSystem loggingSystem, Optional<ExportersManager> exportersManager,
                         @Nullable ApplicationEventPublisher eventPublisher) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.configuration = Objects.requireNonNull(configuration, "configuration must not be null");
        this.loggingSystem = Objects.requireNonNull(loggingSystem, "loggingSystem must not be null");
        this.exportersManager = Objects.requireNonNull(exportersManager, "exportersManager must not be null");
        this.eventPublisher = eventPublisher;
        this.spillConfig = properties.getSpill();

        String configFilePath = properties.getServer() != null
                ? properties.getServer().getConfigFile()
                : "config.json";
        this.configFile = Path.of(configFilePath);
        this.objectMapper = JsonMapper.builder().build();

        loadFromFile();
    }

    public ConfigDto getConfig() {
        fileLock.readLock().lock();
        try {
            var dto = new ConfigDto();
            dto.setEnabled(configuration.isEnabled());
            dto.setPortion(configuration.getPortion());
            dto.setWritingMaxDop(configuration.getWritingMaxDop());
            dto.setCollectedFactor(configuration.getCollectedFactor());
            dto.setTimeZone(configuration.getTimeZone());
            dto.setReadingTimeout(configuration.getReadingTimeout());
            dto.setLoadArchive(configuration.isLoadArchive());
            dto.setMaxConcurrentExporters(configuration.getMaxConcurrentExporters());
            dto.setIdlePauseMs(configuration.getIdlePauseMs());
            dto.setLogPath(configuration.getLogPath());
            dto.setLogRetentionDays(configuration.getLogRetentionDays());
            dto.setLogMaxFileSizeMb(configuration.getLogMaxFileSizeMb());
            dto.setLogFileEnabled(configuration.isLogFileEnabled());

            List<ClstFolder> folders = configuration.getClstFolders();
            if (!folders.isEmpty()) {
                dto.setLogFolder(folders.getFirst().getFolder());
            } else {
                dto.setLogFolder("");
            }

            Map<String, String> logLevels = new LinkedHashMap<>();
            for (String logger : ALLOWED_LOGGERS) {
                var config = loggingSystem.getLoggerConfiguration(logger);
                if (config != null) {
                    logLevels.put(logger, config.getEffectiveLevel().name());
                }
            }
            dto.setLogLevels(logLevels);

            if (spillConfig != null) {
                dto.setSpillDirectory(OnecLogSpillProperties.resolveBaseDirectory(spillConfig.getDirectory()).toString());
                dto.setSpillMaxSizeMb(spillConfig.getMaxSizeMb());
                dto.setSpillReplayIntervalSeconds(spillConfig.getReplayIntervalSeconds());
            }

            return dto;
        } finally {
            fileLock.readLock().unlock();
        }
    }

    public void save(ConfigDto configDto) {
        fileLock.writeLock().lock();
        try {
            // Persist first: persistToFile writes the incoming dto (not the live Configuration),
            // so on failure it throws before any live state is mutated and before the manager is
            // notified — the client gets a 503 instead of a false success with a half-applied
            // runtime. NOTE: if an apply* step below fails after a successful persist, the live
            // Configuration is left partially mutated and is not rolled back (persisted == true);
            // rare, and self-heals on restart from the persisted file.
            persistToFile(configDto);
            applyToConfiguration(configDto);
            applyLogLevels(configDto.getLogLevels());
            applyFileLogging(configDto);
        } finally {
            fileLock.writeLock().unlock();
        }

        notifyExportersManager();
    }

    private void notifyExportersManager() {
        exportersManager.ifPresent(manager -> {
            try {
                manager.applyConfigurationChanges();
            } catch (Exception e) {
                log.error("Failed to apply configuration changes to exporters manager", e);
            }
        });
        if (eventPublisher != null) {
            try {
                eventPublisher.publishEvent(new ConfigSavedEvent(configuration.isEnabled()));
            } catch (Exception e) {
                log.error("Failed to notify listeners after saving configuration", e);
            }
        }
    }

    private void applyToConfiguration(ConfigDto dto) {
        if (dto.getEnabled() != null) {
            configuration.setEnabled(dto.getEnabled());
        }
        configuration.setPortion(dto.getPortion());
        configuration.setWritingMaxDop(dto.getWritingMaxDop());
        configuration.setCollectedFactor(dto.getCollectedFactor());
        configuration.setTimeZone(dto.getTimeZone());
        configuration.setReadingTimeout(dto.getReadingTimeout());
        configuration.setLoadArchive(Boolean.TRUE.equals(dto.getLoadArchive()));
        configuration.setMaxConcurrentExporters(dto.getMaxConcurrentExporters());
        configuration.setIdlePauseMs(dto.getIdlePauseMs());
        configuration.setLogPath(dto.getLogPath());
        configuration.setLogRetentionDays(dto.getLogRetentionDays());
        configuration.setLogMaxFileSizeMb(dto.getLogMaxFileSizeMb());
        configuration.setLogFileEnabled(Boolean.TRUE.equals(dto.getLogFileEnabled()));

        if (spillConfig != null && dto.getSpillMaxSizeMb() > 0) {
            spillConfig.setMaxSizeMb(dto.getSpillMaxSizeMb());
        }

        String logFolder = dto.getLogFolder();
        if (logFolder != null && !logFolder.isBlank()) {
            List<ClstFolder> folders = configuration.getClstFolders();
            if (folders.isEmpty()) {
                var newFolder = new ClstFolder();
                newFolder.setFolder(logFolder);
                configuration.setClstFolders(List.of(newFolder));
            } else {
                var updatedFolder = new ClstFolder();
                updatedFolder.setFolder(logFolder);
                var updatedFolders = new ArrayList<ClstFolder>(folders.size());
                updatedFolders.add(updatedFolder);
                for (int i = 1; i < folders.size(); i++) {
                    updatedFolders.add(folders.get(i));
                }
                configuration.setClstFolders(updatedFolders);
            }
        }
    }

    private void applyLogLevels(Map<String, String> logLevels) {
        if (logLevels == null) {
            return;
        }
        for (var entry : logLevels.entrySet()) {
            if (ALLOWED_LOGGERS.contains(entry.getKey())) {
                LogLevel level = LogLevel.valueOf(entry.getValue());
                loggingSystem.setLogLevel(entry.getKey(), level);
            }
        }
    }

    void applyFileLogging(ConfigDto dto) {
        var factory = LoggerFactory.getILoggerFactory();
        if (!(factory instanceof LoggerContext loggerContext)) {
            log.warn("Cannot configure file logging: unsupported logging system");
            return;
        }

        var rootLogger = loggerContext.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

        var existing = rootLogger.getAppender(FILE_APPENDER_NAME);
        if (existing != null) {
            existing.stop();
            rootLogger.detachAppender(existing);
        }

        if (!Boolean.TRUE.equals(dto.getLogFileEnabled())) {
            return;
        }

        String logPath = dto.getLogPath();
        if (logPath == null || logPath.isBlank()) {
            log.warn("File logging enabled but log path is empty");
            return;
        }

        try {
            Files.createDirectories(Path.of(logPath));
        } catch (IOException e) {
            log.error("Failed to create log directory: {}", logPath, e);
            return;
        }

        var encoder = new PatternLayoutEncoder();
        encoder.setContext(loggerContext);
        encoder.setPattern(FILE_LOG_PATTERN);
        encoder.start();

        var appender = new RollingFileAppender<ILoggingEvent>();
        appender.setContext(loggerContext);
        appender.setName(FILE_APPENDER_NAME);
        appender.setFile(logPath + "/app.log");
        appender.setEncoder(encoder);

        var rollingPolicy = new SizeAndTimeBasedRollingPolicy<ILoggingEvent>();
        rollingPolicy.setContext(loggerContext);
        rollingPolicy.setFileNamePattern(logPath + "/app.%d{yyyy-MM-dd}.%i.log");
        rollingPolicy.setMaxHistory(dto.getLogRetentionDays());
        rollingPolicy.setMaxFileSize(FileSize.valueOf(dto.getLogMaxFileSizeMb() + " MB"));
        rollingPolicy.setParent(appender);
        rollingPolicy.start();

        appender.setRollingPolicy(rollingPolicy);
        appender.start();

        rootLogger.addAppender(appender);
        log.info("File logging enabled: path={}, retention={} days, maxFileSize={} MB",
                logPath, dto.getLogRetentionDays(), dto.getLogMaxFileSizeMb());
    }

    void loadFromFile() {
        try (var inputStream = Files.newInputStream(configFile)) {
            var loaded = objectMapper.readValue(inputStream, ConfigDto.class);
            // Don't override 'enabled' from persisted config — it is controlled
            // by the onec.log.enabled property and runtime UI actions only.
            // A stale "enabled":false in config.json would block all exporters
            // in waitUntilEnabled() until settings are re-saved from the UI.
            loaded.setEnabled(null);
            applyToConfiguration(loaded);
            applyLogLevels(loaded.getLogLevels());
            applyFileLogging(loaded);
            log.info("Loaded configuration from {}", configFile.toAbsolutePath());
        } catch (java.nio.file.NoSuchFileException _) {
            log.debug("Config file not found at {}, using defaults", configFile.toAbsolutePath());
        } catch (Exception e) {
            log.error("Failed to load configuration from {}", configFile.toAbsolutePath(), e);
        }
    }

    private void persistToFile(ConfigDto dto) {
        try {
            ensureParentDirectoryExists();
            Path tempFile = configFile.resolveSibling(configFile.getFileName() + ".tmp");
            try {
                byte[] content = objectMapper.writerWithDefaultPrettyPrinter()
                        .writeValueAsBytes(dto);
                Files.write(tempFile, content);
                atomicMove(tempFile);
            } finally {
                deleteTempFileSilently(tempFile);
            }
        } catch (Exception e) {
            // Catch Exception (not IOException): Jackson serialization throws unchecked. Surface the
            // failure so save() reports it (HTTP 503) instead of a false success.
            throw new PersistenceException("Failed to persist configuration to " + configFile.toAbsolutePath(), e);
        }
    }

    private void atomicMove(Path tempFile) throws IOException {
        try {
            Files.move(tempFile, configFile,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException _) {
            log.debug("Atomic move not supported for config file, falling back to regular move");
            Files.move(tempFile, configFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTempFileSilently(Path tempFile) {
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException _) {
            // temp file cleanup is best-effort
        }
    }

    private void ensureParentDirectoryExists() throws IOException {
        Path parent = configFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }
}
