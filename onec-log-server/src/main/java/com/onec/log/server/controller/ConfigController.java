package com.onec.log.server.controller;

import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.ConfigDto;
import com.onec.log.server.service.ConfigService;
import com.onec.log.server.validation.PathValidator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.boot.logging.LogLevel;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/config")
@Tag(name = "Configuration", description = "Application configuration API")
public class ConfigController {

    private static final Set<LogLevel> ALLOWED_LEVELS = Set.of(
            LogLevel.TRACE, LogLevel.DEBUG, LogLevel.INFO, LogLevel.WARN, LogLevel.ERROR
    );
    private static final String AUDIT_UPDATE_CONFIG = "UPDATE_CONFIG";
    private static final String AUDIT_TARGET_APPLICATION = "application";

    private final ConfigService configService;
    private final AuditLogger auditLogger;

    public ConfigController(ConfigService configService, AuditLogger auditLogger) {
        this.configService = configService;
        this.auditLogger = auditLogger;
    }

    @Operation(summary = "Get current configuration")
    @GetMapping
    public ResponseEntity<ConfigDto> getConfig() {
        return ResponseEntity.ok(configService.getConfig());
    }

    @Operation(summary = "Get default export enabled flag for new exporters")
    @GetMapping("/export-enabled")
    public ResponseEntity<Map<String, Boolean>> getExportEnabled() {
        return ResponseEntity.ok(Map.of("enabled", Boolean.TRUE.equals(configService.getConfig().getEnabled())));
    }

    @Operation(summary = "Update configuration")
    @PostMapping
    public ResponseEntity<ConfigDto> updateConfig(@Valid @RequestBody ConfigDto configDto,
                                                  Principal principal,
                                                  HttpServletRequest httpRequest) {
        validatePaths(configDto, principal, httpRequest);
        validateLogLevels(configDto.getLogLevels());

        configService.save(configDto);
        auditLogLevelChanges(configDto.getLogLevels(), principal, httpRequest);

        auditLogger.logSuccess(principal, httpRequest, AUDIT_UPDATE_CONFIG, AUDIT_TARGET_APPLICATION);
        return ResponseEntity.ok(configDto);
    }

    private void validatePaths(ConfigDto configDto, Principal principal, HttpServletRequest httpRequest) {
        String logFolder = configDto.getLogFolder();
        if (logFolder != null && !logFolder.isBlank()) {
            PathValidator.validate(logFolder)
                    .ifPresent(error -> {
                        auditLogger.logFailure(principal, httpRequest, AUDIT_UPDATE_CONFIG,
                                AUDIT_TARGET_APPLICATION, "Invalid log folder: " + error);
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid log folder: " + error);
                    });
        }

        String logPath = configDto.getLogPath();
        if (logPath != null && !logPath.isBlank()) {
            PathValidator.validate(logPath)
                    .ifPresent(error -> {
                        auditLogger.logFailure(principal, httpRequest, AUDIT_UPDATE_CONFIG,
                                AUDIT_TARGET_APPLICATION, "Invalid log path: " + error);
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid log path: " + error);
                    });
        }
    }

    private void validateLogLevels(Map<String, String> logLevels) {
        if (logLevels == null) {
            return;
        }
        for (var entry : logLevels.entrySet()) {
            if (!ConfigService.ALLOWED_LOGGERS.contains(entry.getKey())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Logger not in allowed list: " + entry.getKey());
            }
            LogLevel level;
            try {
                level = LogLevel.valueOf(entry.getValue());
            } catch (IllegalArgumentException _) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Invalid log level: " + entry.getValue());
            }
            if (!ALLOWED_LEVELS.contains(level)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Log level not allowed: " + level);
            }
        }
    }

    private void auditLogLevelChanges(Map<String, String> logLevels, Principal principal, HttpServletRequest httpRequest) {
        if (logLevels == null) {
            return;
        }
        List<String> changedLevels = new ArrayList<>();
        for (var entry : logLevels.entrySet()) {
            changedLevels.add(entry.getKey() + "=" + entry.getValue());
        }
        if (!changedLevels.isEmpty()) {
            auditLogger.logSuccess(principal, httpRequest, "UPDATE_LOG_LEVELS",
                    String.join(", ", changedLevels));
        }
    }
}
