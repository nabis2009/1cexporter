package com.onec.log.server.service;

import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.DynamicStorageConfig;
import com.onec.log.core.util.FieldEncryptor;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.starter.OnecLogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.CollectionType;

import com.onec.log.core.util.SslUtils;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Service for managing storage configurations with file-based persistence.
 *
 * <p>Storage entries are kept in a ConcurrentHashMap for fast concurrent access
 * and persisted to a JSON file for crash recovery. The persistence follows the
 * same pattern as {@code UserCredentialsStore}: atomic writes via temp-file + move,
 * protected by a ReadWriteLock.
 */
@Service
public class StorageService implements ActiveStorageProvider {

    private static final Logger log = LoggerFactory.getLogger(StorageService.class);

    private final Map<String, StorageDto> storages = new ConcurrentHashMap<>();
    private final StorageConnectionTester connectionTester;
    private final ExporterRegistryService exporterRegistryService;
    private final Path storagesFile;
    private final JsonMapper objectMapper;
    private final FieldEncryptor fieldEncryptor;
    private final ReadWriteLock fileLock = new ReentrantReadWriteLock();

    public StorageService(OnecLogProperties properties, StorageConnectionTester connectionTester,
                           ExporterRegistryService exporterRegistryService) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.connectionTester = Objects.requireNonNull(connectionTester, "connectionTester must not be null");
        this.exporterRegistryService = Objects.requireNonNull(exporterRegistryService, "exporterRegistryService must not be null");

        String storagesFilePath = properties.getServer() != null
                ? properties.getServer().getStoragesFile()
                : "storages.json";
        this.storagesFile = Path.of(storagesFilePath);
        this.objectMapper = JsonMapper.builder()
                .disable(MapperFeature.USE_ANNOTATIONS)
                .build();
        this.fieldEncryptor = FieldEncryptor.forStoragesFile(this.storagesFile);

        loadFromFile();
    }

    public List<StorageDto> findAll() {
        return storages.values().stream()
                .map(StorageService::sanitizeForResponse)
                .toList();
    }

    public Optional<StorageDto> findById(String id) {
        return Optional.ofNullable(storages.get(id))
                .map(StorageService::sanitizeForResponse);
    }

    public StorageDto save(StorageDto dto) {
        Objects.requireNonNull(dto.getType(), "storage type must not be null");
        validateStorageFields(dto);
        String id = (dto.getId() == null || dto.getId().isBlank()) ? generateId(dto) : dto.getId();
        StorageDto merged = mergeSecrets(id, dto);
        StorageDto stored = merged.toBuilder()
                .id(id)
                .status(ConnectionResult.STATUS_UNKNOWN)
                .build();
        fileLock.writeLock().lock();
        try {
            validateNameUniqueness(stored.getName(), stored.getId());
            StorageDto previous = storages.put(stored.getId(), stored);
            try {
                persistToFile();
            } catch (RuntimeException e) {
                // Keep the in-memory map consistent with disk: roll back and surface the failure.
                if (previous != null) {
                    storages.put(stored.getId(), previous);
                } else {
                    storages.remove(stored.getId());
                }
                throw e;
            }
        } finally {
            fileLock.writeLock().unlock();
        }
        log.info("Storage saved: {} ({})", stored.getName(), stored.getType());
        return sanitizeForResponse(stored);
    }

    public boolean delete(String id) {
        fileLock.writeLock().lock();
        try {
            long boundCount = exporterRegistryService.findAll().stream()
                    .filter(reg -> reg.getStorageIds() != null && reg.getStorageIds().contains(id))
                    .count();
            if (boundCount > 0) {
                throw new IllegalStateException(
                        "Cannot delete storage: " + boundCount + " exporter(s) are bound to it");
            }
            StorageDto removed = storages.remove(id);
            if (removed != null) {
                try {
                    persistToFile();
                } catch (RuntimeException e) {
                    storages.put(id, removed); // roll back the removal on persist failure
                    throw e;
                }
                log.info("Storage deleted: {} ({})", removed.getName(), removed.getType());
                return true;
            }
            return false;
        } finally {
            fileLock.writeLock().unlock();
        }
    }

    /**
     * Tests connectivity to the storage backend. The resulting status/lastError
     * is ephemeral (kept in memory only) and not persisted to the storages file.
     */
    public StorageDto testConnection(String id) {
        StorageDto dto = storages.get(id);
        if (dto == null) {
            throw new IllegalArgumentException("Storage not found: " + id);
        }

        ConnectionResult result = connectionTester.test(dto);

        StorageDto updated = storages.compute(id, (key, current) ->
                current != null ? withConnectionResult(current, result) : null);

        return sanitizeForResponse(updated != null ? updated : dto);
    }

    @Override
    public Optional<DynamicStorageConfig> getActiveStorageConfig() {
        return storages.values().stream()
                .findFirst()
                .map(StorageService::toDynamicConfig);
    }

    @Override
    public Optional<DynamicStorageConfig> getStorageConfig(String storageId) {
        return Optional.ofNullable(storages.get(storageId))
                .map(StorageService::toDynamicConfig);
    }

    private static DynamicStorageConfig toDynamicConfig(StorageDto dto) {
        return new DynamicStorageConfig(
                dto.getType(),
                dto.getUrl(),
                dto.getUsername(),
                dto.getPassword(),
                dto.getSeparation(),
                dto.getBearerToken(),
                dto.getTenantId(),
                dto.getGzipEnabled(),
                dto.getProtobufEnabled(),
                dto.getSslInsecure(),
                dto.getTruststorePath(),
                dto.getTruststorePassword(),
                dto.getApiKey(),
                dto.getAccountId(),
                dto.getProjectId(),
                dto.getOutputDirectory(),
                dto.getFileFormat(),
                dto.getMaxFileSizeMb(),
                dto.getRotationEnabled(),
                dto.getDeterministicIds(),
                dto.getRefreshInterval()
        );
    }

    private void loadFromFile() {
        try (var inputStream = Files.newInputStream(storagesFile)) {
            CollectionType listType = objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, StorageDto.class);
            List<StorageDto> loaded = objectMapper.readValue(inputStream, listType);
            boolean needsReEncrypt = false;
            for (StorageDto dto : loaded) {
                if (dto.getId() != null) {
                    StorageDto decrypted = decryptSecrets(dto);
                    needsReEncrypt = needsReEncrypt || hasPlainTextSecrets(dto);
                    storages.put(dto.getId(), decrypted);
                }
            }
            log.info("Loaded {} storage(s) from {}", loaded.size(), storagesFile.toAbsolutePath());
            if (needsReEncrypt) {
                log.info("Encrypting plain-text secrets in {}", storagesFile.toAbsolutePath());
                persistToFile();
            }
        } catch (NoSuchFileException _) {
            log.debug("Storages file not found at {}, starting with empty storage list",
                    storagesFile.toAbsolutePath());
        } catch (Exception e) {
            log.error("Failed to load storages from {}", storagesFile.toAbsolutePath(), e);
        }
    }

    private void persistToFile() {
        try {
            ensureParentDirectoryExists();
            List<StorageDto> encrypted = storages.values().stream()
                    .map(this::encryptSecrets)
                    .toList();
            Path tempFile = storagesFile.resolveSibling(storagesFile.getFileName() + ".tmp");
            try {
                byte[] content = objectMapper.writerWithDefaultPrettyPrinter()
                        .writeValueAsBytes(encrypted);
                Files.write(tempFile, content);
                atomicMove(tempFile);
            } finally {
                deleteTempFileSilently(tempFile);
            }
        } catch (Exception e) {
            // Catch Exception (not IOException): Jackson serialization throws unchecked. Surface the
            // failure to the caller (mapped to HTTP 503) instead of reporting a false success.
            throw new PersistenceException("Failed to persist storages to " + storagesFile.toAbsolutePath(), e);
        }
    }

    private void atomicMove(Path tempFile) throws IOException {
        try {
            Files.move(tempFile, storagesFile,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException _) {
            log.debug("Atomic move not supported for storages file, falling back to regular move");
            Files.move(tempFile, storagesFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTempFileSilently(Path tempFile) {
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException _) {
            // temp file cleanup is best-effort
        }
    }

    private void ensureParentDirectoryExists() throws IOException {
        Path parent = storagesFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private StorageDto encryptSecrets(StorageDto dto) {
        return dto.toBuilder()
                .password(fieldEncryptor.encrypt(dto.getPassword()))
                .apiKey(fieldEncryptor.encrypt(dto.getApiKey()))
                .bearerToken(fieldEncryptor.encrypt(dto.getBearerToken()))
                .truststorePassword(fieldEncryptor.encrypt(dto.getTruststorePassword()))
                .build();
    }

    private StorageDto decryptSecrets(StorageDto dto) {
        return dto.toBuilder()
                .password(fieldEncryptor.decrypt(dto.getPassword()))
                .apiKey(fieldEncryptor.decrypt(dto.getApiKey()))
                .bearerToken(fieldEncryptor.decrypt(dto.getBearerToken()))
                .truststorePassword(fieldEncryptor.decrypt(dto.getTruststorePassword()))
                .build();
    }

    private static boolean hasPlainTextSecrets(StorageDto dto) {
        return isPlainText(dto.getPassword())
                || isPlainText(dto.getApiKey())
                || isPlainText(dto.getBearerToken())
                || isPlainText(dto.getTruststorePassword());
    }

    private static boolean isPlainText(String value) {
        return value != null && !value.isEmpty() && !value.startsWith("{enc}");
    }

    /**
     * Preserves existing sensitive fields (password, apiKey, bearerToken) when the incoming
     * DTO has them set to {@code null} (e.g. during edit, since they are not returned to the client).
     */
    private StorageDto mergeSecrets(String id, StorageDto incoming) {
        StorageDto existing = storages.get(id);
        if (existing == null) {
            return incoming;
        }
        var builder = incoming.toBuilder();
        if (isBlankOrNull(incoming.getPassword())) {
            builder.password(existing.getPassword());
        }
        if (isBlankOrNull(incoming.getApiKey())) {
            builder.apiKey(existing.getApiKey());
        }
        if (isBlankOrNull(incoming.getBearerToken())) {
            builder.bearerToken(existing.getBearerToken());
        }
        if (isBlankOrNull(incoming.getTruststorePassword())) {
            builder.truststorePassword(existing.getTruststorePassword());
        }
        return builder.build();
    }

    private static boolean isBlankOrNull(String value) {
        return value == null || value.isBlank();
    }

    private static StorageDto sanitizeForResponse(StorageDto source) {
        return source.toBuilder()
                .password(null)
                .apiKey(null)
                .bearerToken(null)
                .truststorePassword(null)
                .build();
    }

    private static StorageDto withConnectionResult(StorageDto source, ConnectionResult result) {
        return source.toBuilder()
                .status(result.status())
                .lastError(result.lastError())
                .lastResponse(result.responseTimeMs() != null ? String.valueOf(result.responseTimeMs()) : null)
                .build();
    }

    private static void validateStorageFields(StorageDto dto) {
        if ("file".equals(dto.getType())) {
            if (dto.getOutputDirectory() == null || dto.getOutputDirectory().isBlank()) {
                throw new IllegalArgumentException("Output directory is required for file storage");
            }
        } else {
            if (dto.getUrl() == null || dto.getUrl().isBlank()) {
                throw new IllegalArgumentException("URL is required for " + dto.getType() + " storage");
            }
        }
        validateTruststore(dto);
    }

    private static void validateTruststore(StorageDto dto) {
        String truststorePath = dto.getTruststorePath();
        if (truststorePath == null || truststorePath.isBlank()) {
            return;
        }
        Path path = Path.of(truststorePath);
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("Truststore file not found: " + truststorePath);
        }
        String password = dto.getTruststorePassword();
        char[] passwordChars = (password != null && !password.isEmpty()) ? password.toCharArray() : null;
        try {
            SslUtils.createSslContext(path, passwordChars);
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid truststore '" + truststorePath + "': " + e.getMessage(), e);
        }
    }

    private void validateNameUniqueness(String name, String currentId) {
        if (name == null || name.isBlank()) {
            return;
        }
        boolean duplicate = storages.values().stream()
                .anyMatch(s -> name.equalsIgnoreCase(s.getName()) && !currentId.equals(s.getId()));
        if (duplicate) {
            throw new IllegalArgumentException("Storage name must be unique: " + name);
        }
    }

    private String generateId(StorageDto dto) {
        return dto.getType().toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
