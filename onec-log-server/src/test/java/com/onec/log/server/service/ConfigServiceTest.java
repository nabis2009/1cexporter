package com.onec.log.server.service;

import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ConfigDto;
import com.onec.log.starter.OnecLogProperties;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggerConfiguration;
import org.springframework.boot.logging.LoggingSystem;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ConfigServiceTest {

    @TempDir
    Path tempDir;

    @Mock
    private LoggingSystem loggingSystem;

    private Configuration configuration;
    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        configuration = new Configuration();
        properties = new OnecLogProperties();
    }

    private ConfigService createService(String fileName) {
        var server = properties.getServer();
        server.setConfigFile(tempDir.resolve(fileName).toString());
        return new ConfigService(properties, configuration, loggingSystem);
    }

    @Test
    void shouldStartWithDefaultsWhenFileNotFound() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));

        var service = createService("nonexistent.json");

        ConfigDto dto = service.getConfig();
        assertEquals(1000, dto.getPortion());
        assertFalse(dto.getLoadArchive());
    }

    @Test
    void shouldLoadFromExistingFile() throws Exception {
        Path configFile = tempDir.resolve("config.json");
        Files.writeString(configFile, """
                {
                  "enabled": false,
                  "logFolder": "/data/logs",
                  "portion": 5000,
                  "writingMaxDop": 4,
                  "collectedFactor": 3,
                  "timeZone": "UTC",
                  "readingTimeout": 10,
                  "loadArchive": true,
                  "logPath": "/var/log/app",
                  "logRetentionDays": 7,
                  "logMaxFileSizeMb": 50,
                  "logFileEnabled": false,
                  "logLevels": {"com.onec.log": "DEBUG"}
                }
                """);

        // Simulate production: onecLogConfiguration() sets enabled=true before ConfigService loads file
        configuration.setEnabled(true);

        createService("config.json");

        // 'enabled' from config.json must NOT override the property-based value
        assertTrue(configuration.isEnabled());
        assertEquals(5000, configuration.getPortion());
        assertEquals(4, configuration.getWritingMaxDop());
        assertEquals(3, configuration.getCollectedFactor());
        assertEquals("UTC", configuration.getTimeZone());
        assertEquals(10, configuration.getReadingTimeout());
        assertTrue(configuration.isLoadArchive());
        assertEquals("/var/log/app", configuration.getLogPath());
        assertEquals(7, configuration.getLogRetentionDays());
        assertEquals(50, configuration.getLogMaxFileSizeMb());
        assertFalse(configuration.isLogFileEnabled());
        assertEquals("/data/logs", configuration.getClstFolders().getFirst().getFolder());

        verify(loggingSystem).setLogLevel("com.onec.log", LogLevel.DEBUG);
    }

    @Test
    void shouldSaveAndReload() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));

        var service = createService("config.json");

        var dto = new ConfigDto();
        dto.setEnabled(true);
        dto.setLogFolder("/new/folder");
        dto.setPortion(2000);
        dto.setWritingMaxDop(2);
        dto.setCollectedFactor(5);
        dto.setTimeZone("Europe/Moscow");
        dto.setReadingTimeout(30);
        dto.setLoadArchive(true);
        dto.setMaxConcurrentExporters(30);
        dto.setLogPath("/tmp/logs");
        dto.setLogRetentionDays(14);
        dto.setLogFileEnabled(false);
        dto.setLogLevels(Map.of("com.onec.log", "WARN"));

        service.save(dto);

        assertTrue(Files.exists(tempDir.resolve("config.json")));

        // Reload in a new service to verify persistence
        var freshConfig = new Configuration();
        // Simulate production: onecLogConfiguration() sets enabled=true before ConfigService
        freshConfig.setEnabled(true);
        var freshProperties = new OnecLogProperties();
        freshProperties.getServer().setConfigFile(tempDir.resolve("config.json").toString());
        new ConfigService(freshProperties, freshConfig, loggingSystem);

        // 'enabled' is NOT loaded from file — stays as set by properties
        assertTrue(freshConfig.isEnabled());
        assertEquals(2000, freshConfig.getPortion());
        assertEquals(2, freshConfig.getWritingMaxDop());
        assertEquals(5, freshConfig.getCollectedFactor());
        assertEquals("Europe/Moscow", freshConfig.getTimeZone());
        assertEquals(30, freshConfig.getReadingTimeout());
        assertTrue(freshConfig.isLoadArchive());
        assertEquals(30, freshConfig.getMaxConcurrentExporters());
        assertEquals("/tmp/logs", freshConfig.getLogPath());
        assertEquals(14, freshConfig.getLogRetentionDays());
        assertFalse(freshConfig.isLogFileEnabled());
        assertEquals("/new/folder", freshConfig.getClstFolders().getFirst().getFolder());
    }

    @Test
    void shouldHandleInvalidJsonGracefully() throws Exception {
        Path configFile = tempDir.resolve("bad.json");
        Files.writeString(configFile, "not a json {{{");

        // Should not throw — logs error and uses defaults
        createService("bad.json");

        assertEquals(1000, configuration.getPortion());
    }

    @Test
    void shouldNotCrashOnEmptyLogLevels() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));

        var service = createService("config.json");

        var dto = new ConfigDto();
        dto.setPortion(1000);
        dto.setWritingMaxDop(1);
        dto.setCollectedFactor(2);
        dto.setReadingTimeout(1);
        dto.setLogRetentionDays(30);

        service.save(dto);

        verify(loggingSystem, never()).setLogLevel(anyString(), any());
    }

    @Test
    void shouldEnableAndDisableFileLogging() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));

        var service = createService("config.json");

        var logDir = tempDir.resolve("logs");

        // Enable file logging
        var dto = new ConfigDto();
        dto.setPortion(1000);
        dto.setWritingMaxDop(1);
        dto.setCollectedFactor(2);
        dto.setReadingTimeout(1);
        dto.setLogPath(logDir.toString());
        dto.setLogRetentionDays(7);
        dto.setLogFileEnabled(true);

        service.save(dto);

        assertTrue(configuration.isLogFileEnabled());
        assertTrue(Files.isDirectory(logDir));

        var loggerContext = (ch.qos.logback.classic.LoggerContext) LoggerFactory.getILoggerFactory();
        var rootLogger = loggerContext.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        assertNotNull(rootLogger.getAppender(ConfigService.FILE_APPENDER_NAME));

        // Disable file logging
        dto.setLogFileEnabled(false);
        service.save(dto);

        assertFalse(configuration.isLogFileEnabled());
        assertNull(rootLogger.getAppender(ConfigService.FILE_APPENDER_NAME));
    }

    @Test
    void shouldNotifyExportersManagerOnSave() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));

        ExportersManager mockManager = mock(ExportersManager.class);

        var server = properties.getServer();
        server.setConfigFile(tempDir.resolve("config.json").toString());
        var service = new ConfigService(properties, configuration, loggingSystem, Optional.of(mockManager));

        service.save(createDefaultDto());

        verify(mockManager).applyConfigurationChanges();
    }

    @Test
    void shouldNotFailWhenExportersManagerNotPresent() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));

        var server = properties.getServer();
        server.setConfigFile(tempDir.resolve("config.json").toString());
        var service = new ConfigService(properties, configuration, loggingSystem, Optional.empty());

        assertDoesNotThrow(() -> service.save(createDefaultDto()));
    }

    @Test
    void shouldHandleExportersManagerException() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));

        ExportersManager mockManager = mock(ExportersManager.class);
        doThrow(new RuntimeException("test error")).when(mockManager).applyConfigurationChanges();

        var server = properties.getServer();
        server.setConfigFile(tempDir.resolve("config.json").toString());
        var service = new ConfigService(properties, configuration, loggingSystem, Optional.of(mockManager));

        // Should not throw — error is logged
        assertDoesNotThrow(() -> service.save(createDefaultDto()));
    }

    @Test
    void shouldPreserveEnabledWhenMissingInConfigFile() throws Exception {
        Path configFile = tempDir.resolve("config.json");
        Files.writeString(configFile, """
                {
                  "portion": 5000,
                  "writingMaxDop": 2,
                  "collectedFactor": 3,
                  "readingTimeout": 1,
                  "logRetentionDays": 30
                }
                """);

        // Pre-set enabled to true (as OnecLogProperties would in production)
        configuration.setEnabled(true);

        createService("config.json");

        // enabled should NOT be overridden to false when missing in file
        assertTrue(configuration.isEnabled());
        assertEquals(5000, configuration.getPortion());
    }

    @Test
    void shouldNotOverrideEnabledFromConfigFile() throws Exception {
        Path configFile = tempDir.resolve("config.json");
        Files.writeString(configFile, """
                {
                  "enabled": false,
                  "portion": 3000
                }
                """);

        // In production, onecLogConfiguration() sets enabled=true from onec.log.enabled property
        configuration.setEnabled(true);

        createService("config.json");

        // 'enabled' must remain true despite config.json having "enabled": false
        assertTrue(configuration.isEnabled(), "config.json must not override enabled flag set by properties");
        // Other fields should still be loaded from config.json
        assertEquals(3000, configuration.getPortion());
    }

    @Test
    void shouldApplyEnabledOnRuntimeSave() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));

        configuration.setEnabled(true);
        var service = createService("config.json");

        // Runtime save with enabled=false should work (user explicitly disabling)
        var dto = createDefaultDto();
        dto.setEnabled(false);
        service.save(dto);
        assertFalse(configuration.isEnabled());

        // Runtime save with enabled=true should also work
        dto.setEnabled(true);
        service.save(dto);
        assertTrue(configuration.isEnabled());
    }

    private static ConfigDto createDefaultDto() {
        var dto = new ConfigDto();
        dto.setPortion(5000);
        dto.setWritingMaxDop(2);
        dto.setCollectedFactor(3);
        dto.setReadingTimeout(1);
        dto.setLogRetentionDays(30);
        dto.setLogMaxFileSizeMb(100);
        return dto;
    }

    @Test
    void getConfig_ShouldReturnCurrentState() {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.DEBUG, LogLevel.DEBUG));

        configuration.setPortion(7777);
        configuration.setTimeZone("Asia/Tokyo");

        var service = createService("config.json");

        ConfigDto dto = service.getConfig();
        assertEquals(7777, dto.getPortion());
        assertEquals("Asia/Tokyo", dto.getTimeZone());
        assertEquals("DEBUG", dto.getLogLevels().get("com.onec.log"));
    }

    @Test
    void save_whenPersistFails_throwsAndDoesNotMutateRuntimeConfiguration() throws Exception {
        lenient().when(loggingSystem.getLoggerConfiguration(anyString()))
                .thenReturn(new LoggerConfiguration("com.onec.log", LogLevel.INFO, LogLevel.INFO));
        var service = createService("config.json");
        int originalPortion = configuration.getPortion();

        // Make the config file path a non-empty directory so the atomic move fails.
        Path configFile = tempDir.resolve("config.json");
        Files.createDirectory(configFile);
        Files.writeString(configFile.resolve("blocker"), "x");

        ConfigDto dto = new ConfigDto();
        dto.setPortion(originalPortion + 5000);

        assertThrows(PersistenceException.class, () -> service.save(dto));
        assertEquals(originalPortion, configuration.getPortion(),
                "persist-first: a failed save must not mutate the live Configuration");
    }
}
