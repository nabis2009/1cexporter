package com.onec.log.server.controller;

import com.onec.log.server.dto.StatusDto;
import com.onec.log.server.service.ExportStatusService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/status")
@Tag(name = "Status", description = "Export status API")
public class StatusController {

    private final ExportStatusService exportStatusService;

    public StatusController(ExportStatusService exportStatusService) {
        this.exportStatusService = exportStatusService;
    }

    @Operation(summary = "Get current export status")
    @GetMapping
    public StatusDto getStatus() {
        return exportStatusService.getStatus();
    }
}
