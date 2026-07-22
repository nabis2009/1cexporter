package com.onec.log.server.controller;

import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.server.service.StorageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;

@RestController
@RequestMapping("/api/storages")
@Tag(name = "Storages", description = "Storage management API")
public class StorageController {

    private static final String AUDIT_SAVE_STORAGE = "SAVE_STORAGE";
    private static final String AUDIT_DELETE_STORAGE = "DELETE_STORAGE";
    private static final String AUDIT_TEST_CONNECTION = "TEST_CONNECTION";

    private final StorageService storageService;
    private final AuditLogger auditLogger;

    public StorageController(StorageService storageService, AuditLogger auditLogger) {
        this.storageService = storageService;
        this.auditLogger = auditLogger;
    }

    @Operation(summary = "List all storages")
    @GetMapping
    public List<StorageDto> list() {
        return storageService.findAll();
    }

    @Operation(summary = "Get storage by ID")
    @GetMapping("/{id}")
    public ResponseEntity<StorageDto> get(@PathVariable("id") String id) {
        return storageService.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @Operation(summary = "Create or update a storage")
    @PostMapping
    public StorageDto save(@Valid @RequestBody StorageDto dto,
                           Principal principal,
                           HttpServletRequest httpRequest) {
        try {
            StorageDto saved = storageService.save(dto);
            auditLogger.logSuccess(principal, httpRequest, AUDIT_SAVE_STORAGE, saved.getId());
            return saved;
        } catch (Exception e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_SAVE_STORAGE, dto.getName(), e.getMessage());
            throw e;
        }
    }

    @Operation(summary = "Delete a storage")
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable("id") String id,
                                       Principal principal,
                                       HttpServletRequest httpRequest) {
        try {
            boolean deleted = storageService.delete(id);
            if (!deleted) {
                auditLogger.logFailure(principal, httpRequest, AUDIT_DELETE_STORAGE, id, "Storage not found");
                return ResponseEntity.notFound().build();
            }
            auditLogger.logSuccess(principal, httpRequest, AUDIT_DELETE_STORAGE, id);
            return ResponseEntity.noContent().build();
        } catch (Exception e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_DELETE_STORAGE, id, e.getMessage());
            throw e;
        }
    }

    @Operation(summary = "Test storage connection")
    @PostMapping("/{id}/test")
    public StorageDto testConnection(@PathVariable("id") String id,
                                     Principal principal,
                                     HttpServletRequest httpRequest) {
        StorageDto result = storageService.testConnection(id);
        if ("ERROR".equals(result.getStatus())) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_TEST_CONNECTION,
                    id, result.getLastError());
        } else {
            auditLogger.logSuccess(principal, httpRequest, AUDIT_TEST_CONNECTION, id);
        }
        return result;
    }
}
