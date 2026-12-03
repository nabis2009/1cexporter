package com.onec.log.server.service;

import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.DynamicStorageConfig;
import com.onec.log.core.util.FieldEncryptor;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.starter.OnecLogProperties;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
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
    private final @Nullable ApplicationEventPublisher eventPublisher;
    private final Path storagesFile;
    private final JsonMapper objectMapper;
    private final FieldEncryptor fieldEncryptor;
    private final ReadWriteLock fileLock = new ReentrantReadWriteLock();

    public StorageService(OnecLogProperties properties, StorageConnectionTester connectionTester,
                          ExporterRegistryService exporterRegistryService) {
        this(properties, connectionTester, exporterRegistryService, null);
    }

    @Autowired
    public StorageService(OnecLogProperties properties, StorageConnectionTester connectionTester,
                          ExporterRegistryService exporterRegistryService,
                          @Nullable ApplicationEventPublisher eventPublisher) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.connectionTester = Objects.requireNonNull(connectionTester, "connectionTester must not be null");
        this.exporterRegistryService = Objects.requireNonNull(exporterRegistryService, "exporterRegistryService must not be null");
        this.eventPublisher = eventPublisher;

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

    /**
     * Creates or replaces a storage.
     *
     * <p>The whole read-modify-write runs under the write lock. {@code mergeSecrets} reads
     * {@code storages}, so performing it outside would reopen two races: a concurrent {@code delete}
     * between the read and the {@code put} resurrects the deleted storage with its old secrets (and
     * the rollback below then misfires, because {@code previous} is null), and two concurrent saves
     * lose an update — the one whose incoming password is blank, which is the ordinary UI edit since
     * {@code sanitizeForResponse} strips secrets from responses, writes back a stale password over a
     * fresh one. A password change silently reverting is exactly the failure nobody notices.
     *
     * <p>Doing file I/O under this lock is not new: {@code persistToFile} already runs here, and
     * {@code save} is a rare administrative operation.
     */
    public StorageDto save(StorageDto dto) {
        Objects.requireNonNull(dto.getType(), "storage type must not be null");
        validateRequiredFields(dto);
        String id = (dto.getId() == null || dto.getId().isBlank()) ? generateId(dto) : dto.getId();
        StorageDto response;
        fileLock.writeLock().lock();
        try {
            StorageDto merged = mergeSecrets(id, dto);
            StorageDto stored = merged.toBuilder()
                    .id(id)
                    .status(ConnectionResult.STATUS_UNKNOWN)
                    .build();
            // On the merged DTO, not the incoming one: a UI edit sends truststorePath filled and
            // truststorePassword blank (sanitizeForResponse cleared it), so validating the raw input
            // would open a password-protected .jks with a null password and reject every save.
            validateTruststore(stored);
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
            log.info("Storage saved: {} ({})", stored.getName(), stored.getType());
            response = sanitizeForResponse(stored);
        } finally {
            fileLock.writeLock().unlock();
        }
        publishStorageSaved(id);
        return response;
    }

    private void publishStorageSaved(String storageId) {
        if (eventPublisher == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new StorageSavedEvent(storageId));
        } catch (Exception e) {
            log.error("Failed to notify listeners after saving storage '{}'", storageId, e);
        }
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
    /**
     * Probes a storage and records the outcome on the in-memory entry only.
     *
     * <p>Deliberately outside {@code fileLock}: the connection status is ephemeral and never
     * persisted, so serialising it behind the same lock as {@code save}/{@code delete} would let a
     * slow probe block configuration edits. The trade-off is accepted knowingly — a probe racing a
     * concurrent {@code save} may have its status overwritten by the save, or vice versa. Nothing
     * durable is at stake: the next probe recomputes it.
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

    /**
     * True when the initial read of {@code storages.json} did not complete. Every write path checks it,
     * because "the file could not be read" and "there are no storages" are indistinguishable in the map
     * and only the second is safe to write back.
     *
     * <p>Without the guard the pattern is destructive: a truncated or hand-edited file makes
     * {@code readValue} throw, the map stays empty, the failure is logged and swallowed — and the first
     * {@code save} then persists a one-element list over the file. Every other storage is gone, with the
     * only record of them being the ERROR line at start-up.
     */
    private volatile boolean loadIncomplete;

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
                migratePlainTextSecrets();
            }
        } catch (NoSuchFileException _) {
            // A genuinely absent file is an empty install, not a failed read: writing is safe.
            log.debug("Storages file not found at {}, starting with empty storage list",
                    storagesFile.toAbsolutePath());
        } catch (Exception e) {
            loadIncomplete = true;
            log.error("Failed to load storages from {} — {} storage(s) were read before the failure."
                            + " Saving and deleting are disabled until the file is repaired and the"
                            + " server restarted, so that a partial read cannot overwrite the rest.",
                    storagesFile.toAbsolutePath(), storages.size(), e);
        }
    }

    /**
     * Re-writes the file so legacy plain-text secrets end up encrypted.
     *
     * <p>Has its own {@code catch} rather than sharing the load one: a failure here means the
     * <em>write</em> broke, not the read, and the two need opposite treatment. The map is a complete
     * picture of the file, so writing it later is safe and in fact desirable — raising
     * {@code loadIncomplete} would disable saving until a restart and tell the operator to repair a
     * file that is perfectly intact. What is lost is only the migration: the secrets stay in the clear
     * on disk, still readable, and the next successful save encrypts them.
     */
    private void migratePlainTextSecrets() {
        log.info("Encrypting plain-text secrets in {}", storagesFile.toAbsolutePath());
        try {
            persistToFile();
        } catch (RuntimeException e) {
            log.error("Could not re-write {} to encrypt plain-text secrets. The stored list was read"
                            + " correctly and stays usable; the secrets remain in the clear on disk"
                            + " until the next successful save.",
                    storagesFile.toAbsolutePath(), e);
        }
    }

    private void persistToFile() {
        if (loadIncomplete) {
            // Refuse rather than write what we hold: the map is a partial view of the file, so this
            // write would delete every entry that was not read. Mapped to HTTP 503 by
            // GlobalExceptionHandler — a visible refusal beats a silent truncation.
            throw new PersistenceException(
                    "Refusing to write " + storagesFile.toAbsolutePath()
                            + ": it could not be read at start-up, so the in-memory list is incomplete"
                            + " and writing it would drop the entries that failed to load."
                            + " Repair or restore the file and restart the server"
                            + " (see docs/RUNBOOKS.md, \"storages.json не читается\").");
        }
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
                .password(decryptOrKeep(dto.getPassword(), dto.getId(), "password"))
                .apiKey(decryptOrKeep(dto.getApiKey(), dto.getId(), "apiKey"))
                .bearerToken(decryptOrKeep(dto.getBearerToken(), dto.getId(), "bearerToken"))
                .truststorePassword(
                        decryptOrKeep(dto.getTruststorePassword(), dto.getId(), "truststorePassword"))
                .build();
    }

    /**
     * Decrypts one secret, keeping the stored value when decryption fails.
     *
     * <p>Letting the exception out would abort the load loop in {@link #loadFromFile()} on the first
     * unreadable secret, leaving {@code storages} holding only the entries parsed before it — and the
     * next {@code save}/{@code delete} would call {@link #persistToFile()} and write that truncated
     * map over the file, destroying the rest. That is reachable in practice: a lost
     * {@code .storages.key} (see the runbook) makes every {@code {enc}} value unreadable at once.
     *
     * <p>Keeping the raw value is what makes the outcome non-destructive. The stored string is still
     * ciphertext, so {@link #persistToFile()} round-trips it unchanged ({@code encrypt} is idempotent
     * for real ciphertext) and the secret stays recoverable once the key is restored. A storage whose
     * secret could not be decrypted simply will not connect until the secret is re-entered.
     *
     * <p>Plain text that merely starts with {@code {enc}} — the artefact of the pre-2.9 encrypt bug —
     * lands here too, and is likewise kept as-is; {@code hasPlainTextSecrets} then recognises it and
     * the load path re-encrypts it properly.
     */
    private String decryptOrKeep(String value, String storageId, String field) {
        try {
            return fieldEncryptor.decrypt(value);
        } catch (RuntimeException e) {
            log.warn("Could not decrypt '{}' of storage '{}': {}. Keeping the stored value; the storage"
                            + " will not connect until the secret is re-entered.",
                    field, storageId, e.getMessage());
            return value;
        }
    }

    private static boolean hasPlainTextSecrets(StorageDto dto) {
        return isPlainText(dto.getPassword())
                || isPlainText(dto.getApiKey())
                || isPlainText(dto.getBearerToken())
                || isPlainText(dto.getTruststorePassword());
    }

    private static boolean isPlainText(String value) {
        return value != null && !value.isEmpty() && !FieldEncryptor.isEncrypted(value);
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

    /**
     * Field-shape checks that need no shared state, so they stay outside the lock.
     *
     * <p>Truststore validation is deliberately <em>not</em> here: it depends on the merged password
     * and therefore has to run under the lock — see {@link #save}.
     */
    private static void validateRequiredFields(StorageDto dto) {
        if ("file".equals(dto.getType())) {
            if (dto.getOutputDirectory() == null || dto.getOutputDirectory().isBlank()) {
                throw new IllegalArgumentException("Output directory is required for file storage");
            }
        } else {
            if (dto.getUrl() == null || dto.getUrl().isBlank()) {
                throw new IllegalArgumentException("URL is required for " + dto.getType() + " storage");
            }
        }
    }

    private static void validateTruststore(StorageDto dto) {
        String truststorePath = dto.getTruststorePath();
        if (truststorePath == null || truststorePath.isBlank()) {
            return;
        }
        try {
            SslUtils.createSslContext(truststorePath, dto.getTruststorePassword());
        } catch (NoSuchFileException e) {
            throw new IllegalArgumentException("Truststore file not found: " + truststorePath, e);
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
