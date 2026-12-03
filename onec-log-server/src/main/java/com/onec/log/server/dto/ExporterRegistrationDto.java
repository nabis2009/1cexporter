package com.onec.log.server.dto;

import com.onec.log.server.validation.ValidStorageIds;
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

    /** Регистрация папки кластера: все базы из её {@code 1CV8Clst.lst}. */
    public static final String TYPE_FOLDER = "folder";

    /** Прямая регистрация: одна база по пути. */
    public static final String TYPE_DIRECT = "direct";

    /*
     * Статус регистрации (термин в GLOSSARY.md) — словарь регистрации, а не строки экспортёра. Токены
     * RUNNING и ERROR совпадают со статусами строки в /api/status намеренно: фронтенд рисует их одной
     * картой бейджей. Остальных у экспортёра не бывает.
     */

    /** Добавлена, но не запущена: выключена при добавлении или запуск ничего не поднял. */
    public static final String STATUS_REGISTERED = "REGISTERED";

    /** Хотя бы один экспортёр регистрации выполняется или ждёт очереди. */
    public static final String STATUS_RUNNING = "RUNNING";

    /** Отказ хотя бы одного экспортёра регистрации — или несостоявшийся запуск самой регистрации. */
    public static final String STATUS_ERROR = "ERROR";

    /** Регистрация выключена оператором ({@code enabled: false}). */
    public static final String STATUS_DISABLED = "DISABLED";

    /** У регистрации нет хранилищ — запускать нечего. */
    public static final String STATUS_NO_STORAGE = "NO_STORAGE";

    private String id;

    @NotBlank(message = "Exporter type is required")
    @Pattern(regexp = "^(" + TYPE_FOLDER + "|" + TYPE_DIRECT + ")$",
            message = "Type must be '" + TYPE_FOLDER + "' or '" + TYPE_DIRECT + "'")
    private String type;

    private String folder;

    private String path;

    private String name;

    private String mask;

    private String template;

    @NotEmpty(message = "At least one storage ID is required")
    @ValidStorageIds
    private List<String> storageIds;

    @Builder.Default
    private Boolean enabled = true;

    @Builder.Default
    private String status = STATUS_REGISTERED;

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
