package com.onec.log.server.dto;

import jakarta.validation.constraints.NotBlank;

public record ExporterActionRequest(@NotBlank String key) {
}
