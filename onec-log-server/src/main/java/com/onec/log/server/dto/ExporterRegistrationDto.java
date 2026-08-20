package com.onec.log.server.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSetter;

import java.time.Instant;
import java.util.List;

@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class ExporterRegistrationDto {

    private String id;

    @NotBlank(message = "Exporter type is required")
    @Pattern(regexp = "^(folder|direct)$", message = "Type must be 'folder' or 'direct'")
    private String type;

    private String folder;

    private String path;

    private String name;

    private String mask;

    private String template;

    @NotEmpty(message = "At least one storage ID is required")
    private List<String> storageIds;

    @Builder.Default
    private Boolean enabled = true;

    @Builder.Default
    private String status = "REGISTERED";

    @Builder.Default
    private Instant createdAt = Instant.now();

    /**
     * Ключи экспортёров этой регистрации, остановленных оператором явно через {@code POST /stop}.
     *
     * <p>Хранятся списком ключей, а не отдельным статусом регистрации: {@code /stop} принимает один
     * ключ, а folder-регистрация покрывает много инфобаз, поэтому статус на регистрацию погасил бы
     * после рестарта всю папку вместо одной инфобазы. Форма ключа значима — композитный ключ гасит
     * один экспортёр, голый путь все экспортёры пути.
     *
     * <p>Применяется при старте приложения ({@code ExporterAutoStarter}) до подъёма экспортёров и
     * снимается через {@code POST /start}.
     */
    @Builder.Default
    private List<String> suppressedKeys = List.of();

    /**
     * Backward-compatible setter for legacy JSON with single {@code "storageId"} field.
     */
    @JsonSetter("storageId")
    public void setStorageId(String storageId) {
        this.storageIds = storageId != null ? List.of(storageId) : null;
    }

    /**
     * Returns the first storage ID for backward compatibility.
     *
     * @return first storage ID, or null if empty
     */
    @JsonIgnore
    public String getStorageId() {
        return storageIds != null && !storageIds.isEmpty() ? storageIds.getFirst() : null;
    }

    @JsonGetter("storageIds")
    public List<String> getStorageIds() {
        return storageIds;
    }

    @JsonSetter("storageIds")
    public void setStorageIds(List<String> storageIds) {
        this.storageIds = storageIds;
    }
}
