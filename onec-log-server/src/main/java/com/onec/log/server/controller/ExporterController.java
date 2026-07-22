package com.onec.log.server.controller;

import com.onec.log.manager.ClstFolder;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.TemplateItem;
import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.AddClstFolderRequest;
import com.onec.log.server.dto.AddDirectExporterRequest;
import com.onec.log.server.dto.ExporterActionRequest;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.service.ExporterRegistryService;
import com.onec.log.server.service.StorageService;
import com.onec.log.server.validation.PathValidator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.onec.log.manager.ExporterKey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.Principal;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@RestController
@RequestMapping("/api/exporters")
@Tag(name = "Exporters", description = "Exporter management API")
public class ExporterController {

    private static final Logger log = LoggerFactory.getLogger(ExporterController.class);
    private static final String TYPE_FOLDER = "folder";
    private static final String TYPE_DIRECT = "direct";
    private static final String STATUS_RUNNING = "RUNNING";
    private static final String RESPONSE_MESSAGE = "message";
    private static final String RESPONSE_REGISTRATION_ID = "registrationId";
    private static final String AUDIT_UPDATE_EXPORTER = "UPDATE_EXPORTER";
    private static final String AUDIT_DELETE_EXPORTER = "DELETE_EXPORTER";
    private static final String AUDIT_ADD_CLST_FOLDER = "ADD_CLST_FOLDER";
    private static final String AUDIT_ADD_DIRECT_EXPORTER = "ADD_DIRECT_EXPORTER";
    private static final String AUDIT_STOP_EXPORTER = "STOP_EXPORTER";

    private final Optional<ExportersManager> exportersManager;
    private final ExporterRegistryService registryService;
    private final StorageService storageService;
    private final AuditLogger auditLogger;

    public ExporterController(Optional<ExportersManager> exportersManager,
                              ExporterRegistryService registryService,
                              StorageService storageService,
                              AuditLogger auditLogger) {
        this.exportersManager = exportersManager;
        this.registryService = registryService;
        this.storageService = storageService;
        this.auditLogger = auditLogger;
    }

    @Operation(summary = "List all registered exporters")
    @GetMapping
    public List<ExporterRegistrationDto> list() {
        List<ExporterRegistrationDto> registrations = registryService.findAll();
        var activeKeys = exportersManager.map(ExportersManager::getActiveExporters)
                .orElse(Collections.emptySet());
        return registrations.stream()
                .map(reg -> reg.toBuilder()
                        .status(resolveStatus(reg, activeKeys))
                        .build())
                .toList();
    }

    @Operation(summary = "Get registered exporter by ID")
    @GetMapping("/{id}")
    public ResponseEntity<ExporterRegistrationDto> get(@PathVariable("id") String id) {
        return registryService.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @Operation(summary = "Update a registered exporter")
    @PutMapping("/{id}")
    public ResponseEntity<ExporterRegistrationDto> update(@PathVariable("id") String id,
                                                           @Valid @RequestBody ExporterRegistrationDto dto,
                                                           Principal principal,
                                                           HttpServletRequest httpRequest) {
        Optional<ExporterRegistrationDto> existing = registryService.findById(id);
        if (existing.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        validatePaths(dto);
        if (dto.getStorageIds() != null) {
            validateStoragesExist(dto.getStorageIds());
        }

        try {
            stopExporterForRegistration(existing.get());

            ExporterRegistrationDto updated = dto.toBuilder()
                    .id(id)
                    .createdAt(existing.get().getCreatedAt())
                    .build();
            ExporterRegistrationDto saved = registryService.save(updated);

            startExporterForRegistration(saved);

            auditLogger.logSuccess(principal, httpRequest, AUDIT_UPDATE_EXPORTER, id);
            return ResponseEntity.ok(saved);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            logFailureSafely(principal, httpRequest, AUDIT_UPDATE_EXPORTER, id, e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to update exporter");
        }
    }

    @Operation(summary = "Delete a registered exporter")
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable("id") String id,
                                       Principal principal,
                                       HttpServletRequest httpRequest) {
        Optional<ExporterRegistrationDto> existing = registryService.findById(id);
        if (existing.isEmpty()) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_DELETE_EXPORTER, id, "Not found");
            return ResponseEntity.notFound().build();
        }

        try {
            stopExporterForRegistration(existing.get());
            registryService.delete(id);
            auditLogger.logSuccess(principal, httpRequest, AUDIT_DELETE_EXPORTER, id);
            return ResponseEntity.noContent().build();
        } catch (Exception e) {
            logFailureSafely(principal, httpRequest, AUDIT_DELETE_EXPORTER, id, e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to delete exporter");
        }
    }

    @Operation(summary = "Add cluster folder and start monitoring")
    @PostMapping("/folders")
    public ResponseEntity<Map<String, Object>> addClstFolder(@Valid @RequestBody AddClstFolderRequest request,
                                                              Principal principal,
                                                              HttpServletRequest httpRequest) {
        ExportersManager manager = requireManager();

        PathValidator.validate(request.folder())
                .ifPresent(error -> {
                    auditLogger.logFailure(principal, httpRequest, AUDIT_ADD_CLST_FOLDER,
                            request.folder(), "Invalid path: " + error);
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid path: " + error);
                });

        try {
            validateStoragesExist(request.storageIds());

            String mask = request.mask() != null && !request.mask().isBlank()
                    ? request.mask().trim() : ".*";
            String template = request.template() != null && !request.template().isBlank()
                    ? request.template().trim() : "[IBNAME]";

            ClstFolder clstFolder = new ClstFolder();
            clstFolder.setFolder(request.folder().trim());
            clstFolder.setTemplates(List.of(new TemplateItem(mask, template)));

            boolean enabled = resolveEnabled(request.enabled());

            int started = 0;
            if (enabled) {
                started = manager.addClstFolder(clstFolder, request.storageIds());
            }

            ExporterRegistrationDto registration = ExporterRegistrationDto.builder()
                    .type(TYPE_FOLDER)
                    .folder(request.folder().trim())
                    .mask(mask)
                    .template(template)
                    .storageIds(request.storageIds())
                    .enabled(enabled)
                    .status(enabled ? STATUS_RUNNING : "REGISTERED")
                    .createdAt(Instant.now())
                    .build();
            ExporterRegistrationDto saved = registryService.save(registration);

            auditLogger.logSuccess(principal, httpRequest, AUDIT_ADD_CLST_FOLDER, request.folder());
            return ResponseEntity.ok(Map.of(
                    RESPONSE_MESSAGE, enabled ? "Cluster folder added" : "Cluster folder registered (disabled)",
                    "exportersStarted", started,
                    RESPONSE_REGISTRATION_ID, saved.getId()
            ));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_ADD_CLST_FOLDER,
                    request.folder(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @Operation(summary = "Add direct exporter for a specific info base")
    @PostMapping("/direct")
    public ResponseEntity<Map<String, Object>> addDirectExporter(@Valid @RequestBody AddDirectExporterRequest request,
                                                                  Principal principal,
                                                                  HttpServletRequest httpRequest) {
        ExportersManager manager = requireManager();

        PathValidator.validate(request.path())
                .ifPresent(error -> {
                    auditLogger.logFailure(principal, httpRequest, AUDIT_ADD_DIRECT_EXPORTER,
                            request.path(), "Invalid path: " + error);
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid path: " + error);
                });

        try {
            validateStoragesExist(request.storageIds());

            boolean enabled = resolveEnabled(request.enabled());

            boolean started = false;
            if (enabled) {
                started = manager.addDirectExporter(request.path().trim(), request.name().trim(), request.storageIds());
            }

            ExporterRegistrationDto registration = ExporterRegistrationDto.builder()
                    .type(TYPE_DIRECT)
                    .path(request.path().trim())
                    .name(request.name().trim())
                    .storageIds(request.storageIds())
                    .enabled(enabled)
                    .status(started ? STATUS_RUNNING : "REGISTERED")
                    .createdAt(Instant.now())
                    .build();
            ExporterRegistrationDto saved = registryService.save(registration);

            auditLogger.logSuccess(principal, httpRequest, AUDIT_ADD_DIRECT_EXPORTER, request.path());

            if (started) {
                return ResponseEntity.ok(Map.of(
                        RESPONSE_MESSAGE, "Exporter started",
                        "started", true,
                        RESPONSE_REGISTRATION_ID, saved.getId()
                ));
            } else {
                String message = enabled ? "Exporter already running or log not found" : "Exporter registered (disabled)";
                return ResponseEntity.ok(Map.of(
                        RESPONSE_MESSAGE, message,
                        "started", false,
                        RESPONSE_REGISTRATION_ID, saved.getId()
                ));
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_ADD_DIRECT_EXPORTER,
                    request.path(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @Operation(summary = "Stop an exporter by key")
    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopExporter(@Valid @RequestBody ExporterActionRequest request,
                                                             Principal principal,
                                                             HttpServletRequest httpRequest) {
        ExportersManager manager = requireManager();

        try {
            boolean stopped = manager.stopExporterByKey(request.key());
            if (stopped) {
                auditLogger.logSuccess(principal, httpRequest, AUDIT_STOP_EXPORTER, request.key());
                return ResponseEntity.ok(Map.of(RESPONSE_MESSAGE, "Exporter stopped", "stopped", true));
            } else {
                auditLogger.logFailure(principal, httpRequest, AUDIT_STOP_EXPORTER,
                        request.key(), "Exporter not found");
                return ResponseEntity.ok(Map.of(RESPONSE_MESSAGE, "Exporter not found", "stopped", false));
            }
        } catch (Exception e) {
            logFailureSafely(principal, httpRequest, AUDIT_STOP_EXPORTER, request.key(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to stop exporter");
        }
    }

    private void startExporterForRegistration(ExporterRegistrationDto reg) {
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null || !Boolean.TRUE.equals(reg.getEnabled())) {
            return;
        }

        try {
            if (TYPE_FOLDER.equals(reg.getType())) {
                ClstFolder clstFolder = new ClstFolder();
                clstFolder.setFolder(reg.getFolder());
                String mask = reg.getMask() != null ? reg.getMask() : ".*";
                String template = reg.getTemplate() != null ? reg.getTemplate() : "[IBNAME]";
                clstFolder.setTemplates(List.of(new TemplateItem(mask, template)));
                manager.addClstFolder(clstFolder, reg.getStorageIds(), reg.getId());
            } else if (TYPE_DIRECT.equals(reg.getType())) {
                manager.addDirectExporter(reg.getPath(), reg.getName(), reg.getStorageIds());
            }
            registryService.updateStatus(reg.getId(), STATUS_RUNNING);
        } catch (Exception e) {
            log.warn("Failed to start exporter for registration: id={}", reg.getId(), e);
            registryService.updateStatus(reg.getId(), "ERROR");
        }
    }

    private void stopExporterForRegistration(ExporterRegistrationDto reg) {
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null) {
            return;
        }

        if (TYPE_DIRECT.equals(reg.getType()) && reg.getPath() != null) {
            manager.stopExporterByKey(reg.getPath());
        } else if (TYPE_FOLDER.equals(reg.getType())) {
            if (reg.getId() != null) {
                manager.removeClstFolder(reg.getId());
            } else if (reg.getFolder() != null) {
                manager.getActiveExporters().stream()
                        .filter(key -> ExporterKey.path(key).startsWith(reg.getFolder()))
                        .forEach(manager::stopExporterByKey);
            }
        }
    }

    private void validatePaths(ExporterRegistrationDto dto) {
        if (TYPE_FOLDER.equals(dto.getType()) && dto.getFolder() != null) {
            PathValidator.validate(dto.getFolder())
                    .ifPresent(error -> {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                "Invalid folder path: " + error);
                    });
        }
        if (TYPE_DIRECT.equals(dto.getType()) && dto.getPath() != null) {
            PathValidator.validate(dto.getPath())
                    .ifPresent(error -> {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                "Invalid path: " + error);
                    });
        }
    }

    private static boolean isActive(ExporterRegistrationDto reg, Set<String> activeKeys) {
        if (TYPE_DIRECT.equals(reg.getType()) && reg.getPath() != null) {
            return activeKeys.stream()
                    .anyMatch(key -> ExporterKey.path(key).equals(reg.getPath()));
        }
        if (TYPE_FOLDER.equals(reg.getType()) && reg.getFolder() != null) {
            return activeKeys.stream()
                    .anyMatch(key -> ExporterKey.path(key).startsWith(reg.getFolder()));
        }
        return false;
    }

    private ExportersManager requireManager() {
        return exportersManager.orElseThrow(() ->
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ExportersManager is not available"));
    }

    private static String resolveStatus(ExporterRegistrationDto reg, Set<String> activeKeys) {
        if (!Boolean.TRUE.equals(reg.getEnabled())) {
            return "DISABLED";
        }
        return isActive(reg, activeKeys) ? STATUS_RUNNING : reg.getStatus();
    }

    private static boolean resolveEnabled(Boolean enabled) {
        return enabled == null || enabled;
    }

    private void logFailureSafely(Principal principal, HttpServletRequest httpRequest,
                                  String action, String target, String reason) {
        try {
            auditLogger.logFailure(principal, httpRequest, action, target, reason);
        } catch (Exception _) {
            // Prevent audit logging failure from masking the original exception
        }
    }

    private void validateStoragesExist(List<String> storageIds) {
        if (storageIds == null) {
            return;
        }
        for (String storageId : storageIds) {
            if (storageService.findById(storageId).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Storage not found: " + storageId);
            }
        }
    }
}
