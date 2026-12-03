package com.onec.log.server.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onec.log.server.validation.StorageIdRules;
import com.onec.log.server.validation.ValidStorageUrl;
import com.onec.log.starter.validation.SafePath;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.StringJoiner;

@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@ValidStorageUrl
public class StorageDto {
    private static final String MASKED = "***";

    @Pattern(regexp = StorageIdRules.SEPARATOR_FREE, message = StorageIdRules.MESSAGE)
    private String id;

    @NotBlank(message = "Storage type is required")
    @Pattern(regexp = "^(clickhouse|elasticsearch|opensearch|logstash|loki|alloy|victorialogs|file)$",
            message = "Storage type must be one of: clickhouse, elasticsearch, opensearch, logstash, loki, alloy, victorialogs, file")
    private String type;

    @NotBlank(message = "Storage name is required")
    private String name;

    /**
     * Формат зависит от {@link #type} — правило задаёт {@code @ValidStorageUrl} на классе.
     * Поле намеренно без собственного {@code @ValidUrl}: два правила на одно поле дали бы две
     * ошибки на одну причину.
     */
    private String url;

    private String username;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String password;

    @Builder.Default
    private Boolean sslEnabled = false;
    @Builder.Default
    private Boolean sslInsecure = false;
    @SafePath
    private String certPath;
    @SafePath
    private String keyPath;
    @SafePath
    private String truststorePath;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String truststorePassword;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String apiKey;

    @Pattern(regexp = "^[HDM]$", message = "Separation must be H, D, or M")
    private String separation;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String bearerToken;

    private String tenantId;
    @Builder.Default
    private Boolean gzipEnabled = false;
    @Builder.Default
    private Boolean protobufEnabled = false;
    private String accountId;
    private String projectId;

    private String outputDirectory;
    @Pattern(regexp = "^(json|csv|log)$", message = "File format must be json, csv, or log")
    private String fileFormat;
    private Long maxFileSizeMb;
    private Boolean rotationEnabled;

    /**
     * Whether to use a deterministic document {@code _id} (Elasticsearch / OpenSearch only)
     * for exactly-once dedup on retry. Default {@code null}/{@code false} (auto-generated id,
     * higher throughput).
     */
    private Boolean deterministicIds;

    /**
     * Refresh interval applied to the index template for newly created indices
     * (Elasticsearch / OpenSearch only). Format: ES/OS time units ({@code 30s}, {@code 1m})
     * or {@code -1} to disable. {@code null}/blank falls back to the storage default
     * ({@code 30s}).
     */
    @Pattern(regexp = "^(-1|\\d+(ms|s|m|h|d))?$",
            message = "refreshInterval must be a positive ES/OS time value (e.g. 30s, 1m), -1, or empty")
    private String refreshInterval;

    private String status;
    private String lastError;
    private Long totalRows;
    private String totalSize;
    private Integer exportersCount;
    private String lastResponse;
    private Integer indicesCount;

    @Override
    public String toString() {
        return new StringJoiner(", ", "StorageDto(", ")")
                .add("id=" + id)
                .add("type=" + type)
                .add("name=" + name)
                .add("url=" + url)
                .add("username=" + username)
                .add("password=" + (password != null ? MASKED : "null"))
                .add("sslEnabled=" + sslEnabled)
                .add("sslInsecure=" + sslInsecure)
                .add("certPath=" + certPath)
                .add("keyPath=" + keyPath)
                .add("truststorePath=" + truststorePath)
                .add("truststorePassword=" + (truststorePassword != null ? MASKED : "null"))
                .add("apiKey=" + (apiKey != null ? MASKED : "null"))
                .add("separation=" + separation)
                .add("bearerToken=" + (bearerToken != null ? MASKED : "null"))
                .add("tenantId=" + tenantId)
                .add("gzipEnabled=" + gzipEnabled)
                .add("protobufEnabled=" + protobufEnabled)
                .add("accountId=" + accountId)
                .add("projectId=" + projectId)
                .add("outputDirectory=" + outputDirectory)
                .add("fileFormat=" + fileFormat)
                .add("maxFileSizeMb=" + maxFileSizeMb)
                .add("rotationEnabled=" + rotationEnabled)
                .add("deterministicIds=" + deterministicIds)
                .add("refreshInterval=" + refreshInterval)
                .add("status=" + status)
                .add("lastError=" + lastError)
                .add("totalRows=" + totalRows)
                .add("totalSize=" + totalSize)
                .add("exportersCount=" + exportersCount)
                .add("lastResponse=" + lastResponse)
                .add("indicesCount=" + indicesCount)
                .toString();
    }
}
