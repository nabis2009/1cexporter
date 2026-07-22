package com.onec.log.server.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

public record AddDirectExporterRequest(
        @NotBlank String path,
        @NotBlank String name,
        @NotEmpty List<String> storageIds,
        Boolean enabled
) {
    @JsonCreator
    public AddDirectExporterRequest(
            @JsonProperty("path") String path,
            @JsonProperty("name") String name,
            @JsonProperty("storageIds") List<String> storageIds,
            @JsonProperty("storageId") String storageId,
            @JsonProperty("enabled") Boolean enabled
    ) {
        this(path, name, resolveStorageIds(storageIds, storageId), enabled);
    }

    private static List<String> resolveStorageIds(List<String> storageIds, String storageId) {
        if (storageIds != null) {
            return storageIds;
        }
        return storageId != null ? List.of(storageId) : null;
    }
}
