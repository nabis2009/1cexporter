package com.onec.log.server.service;

import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.starter.OnecLogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.CollectionType;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
 * Service for managing exporter registrations with file-based persistence.
 *
 * <p>Exporter entries are kept in a ConcurrentHashMap for fast concurrent access
 * and persisted to a JSON file for crash recovery. The persistence follows the
 * same pattern as {@link StorageService}: atomic writes via temp-file + move,
 * protected by a ReadWriteLock.
 */
@Service
public class ExporterRegistryService {

    private static final Logger log = LoggerFactory.getLogger(ExporterRegistryService.class);

    private final Map<String, ExporterRegistrationDto> exporters = new ConcurrentHashMap<>();
    private final Path exportersFile;
    private final JsonMapper objectMapper;
    private final ReadWriteLock fileLock = new ReentrantReadWriteLock();

    public ExporterRegistryService(OnecLogProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");

        String exportersFilePath = properties.getServer() != null
                ? properties.getServer().getExportersFile()
                : "exporters.json";
        this.exportersFile = Path.of(exportersFilePath);
        this.objectMapper = JsonMapper.builder().build();

        loadFromFile();
    }

    public List<ExporterRegistrationDto> findAll() {
        return List.copyOf(exporters.values());
    }

    public Optional<ExporterRegistrationDto> findById(String id) {
        return Optional.ofNullable(exporters.get(id));
    }

    public ExporterRegistrationDto save(ExporterRegistrationDto dto) {
        Objects.requireNonNull(dto.getType(), "exporter type must not be null");

        String id = (dto.getId() == null || dto.getId().isBlank()) ? generateId(dto) : dto.getId();
        ExporterRegistrationDto stored = dto.toBuilder()
                .id(id)
                .build();

        fileLock.writeLock().lock();
        try {
            ExporterRegistrationDto previous = exporters.put(stored.getId(), stored);
            try {
                persistToFile();
            } catch (RuntimeException e) {
                if (previous != null) {
                    exporters.put(stored.getId(), previous);
                } else {
                    exporters.remove(stored.getId());
                }
                throw e;
            }
        } finally {
            fileLock.writeLock().unlock();
        }

        log.info("Exporter registration saved: {} ({})", stored.getName(), stored.getType());
        return stored;
    }

    public boolean delete(String id) {
        fileLock.writeLock().lock();
        try {
            ExporterRegistrationDto removed = exporters.remove(id);
            if (removed != null) {
                try {
                    persistToFile();
                } catch (RuntimeException e) {
                    exporters.put(id, removed); // roll back the removal on persist failure
                    throw e;
                }
                log.info("Exporter registration deleted: {} ({})", removed.getName(), removed.getType());
                return true;
            }
            return false;
        } finally {
            fileLock.writeLock().unlock();
        }
    }

    /**
     * Атомарно применяет мутатор к регистрации: чтение, мутация и запись идут под одним замком.
     *
     * <p>Существует потому, что связка {@code findById} → мутация → {@link #save} снаружи атомарной
     * не является. Замок здесь защищает только файловый ввод-вывод, поэтому в окне между чтением и
     * записью успевает пройти второй такой же вызов, и его правка молча теряется — последний
     * записавший затирает список целиком. Для полей вроде {@code suppressedKeys} это означает
     * потерянную остановку: в {@code exporters.json} ключа нет, и после рестарта экспортёр
     * поднимается как ни в чём не бывало.
     *
     * <p>Мутатор выполняется под write-замком, поэтому обязан быть быстрым и чистым: никакого
     * ввода-вывода и никаких вызовов наружу (в частности, в {@code ExportersManager}) — иначе
     * появится порядок захвата замков, которого больше нигде нет. Побочные эффекты вызывающий
     * делает уже после возврата, по разнице между прежним и новым значением.
     *
     * @param id      идентификатор регистрации
     * @param mutator превращает текущее состояние в новое; {@code id} менять не должен
     * @return обновлённая регистрация или {@link Optional#empty()}, если её уже нет
     */
    public Optional<ExporterRegistrationDto> updateAtomically(
            String id, java.util.function.UnaryOperator<ExporterRegistrationDto> mutator) {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(mutator, "mutator must not be null");

        fileLock.writeLock().lock();
        try {
            ExporterRegistrationDto current = exporters.get(id);
            if (current == null) {
                return Optional.empty();
            }

            ExporterRegistrationDto updated = mutator.apply(current).toBuilder().id(id).build();
            exporters.put(id, updated);
            try {
                persistToFile();
            } catch (RuntimeException e) {
                exporters.put(id, current);
                throw e;
            }
            return Optional.of(updated);
        } finally {
            fileLock.writeLock().unlock();
        }
    }

    public ExporterRegistrationDto updateStatus(String id, String status) {
        fileLock.writeLock().lock();
        try {
            ExporterRegistrationDto previous = exporters.get(id);
            if (previous == null) {
                return null;
            }
            if (Objects.equals(previous.getStatus(), status)) {
                return previous;
            }
            ExporterRegistrationDto updated = previous.toBuilder().status(status).build();
            exporters.put(id, updated);
            try {
                persistToFile();
            } catch (RuntimeException e) {
                exporters.put(id, previous);
                throw e;
            }
            return updated;
        } finally {
            fileLock.writeLock().unlock();
        }
    }

    void loadFromFile() {
        try (var inputStream = Files.newInputStream(exportersFile)) {
            CollectionType listType = objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, ExporterRegistrationDto.class);
            List<ExporterRegistrationDto> loaded = objectMapper.readValue(inputStream, listType);
            for (ExporterRegistrationDto dto : loaded) {
                if (dto.getId() != null) {
                    exporters.put(dto.getId(), dto);
                }
            }
            log.info("Loaded {} exporter registration(s) from {}", loaded.size(), exportersFile.toAbsolutePath());
        } catch (NoSuchFileException _) {
            log.debug("Exporters file not found at {}, starting with empty list",
                    exportersFile.toAbsolutePath());
        } catch (Exception e) {
            log.error("Failed to load exporter registrations from {}", exportersFile.toAbsolutePath(), e);
        }
    }

    private void persistToFile() {
        try {
            ensureParentDirectoryExists();
            Path tempFile = exportersFile.resolveSibling(exportersFile.getFileName() + ".tmp");
            try {
                byte[] content = objectMapper.writerWithDefaultPrettyPrinter()
                        .writeValueAsBytes(List.copyOf(exporters.values()));
                Files.write(tempFile, content);
                atomicMove(tempFile);
            } finally {
                deleteTempFileSilently(tempFile);
            }
        } catch (Exception e) {
            // Catch Exception (not IOException): Jackson serialization throws unchecked. Surface the
            // failure so the caller does not report a false success (mapped to HTTP 503).
            throw new PersistenceException(
                    "Failed to persist exporter registrations to " + exportersFile.toAbsolutePath(), e);
        }
    }

    private void atomicMove(Path tempFile) throws IOException {
        try {
            Files.move(tempFile, exportersFile,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException _) {
            log.debug("Atomic move not supported for exporters file, falling back to regular move");
            Files.move(tempFile, exportersFile, StandardCopyOption.REPLACE_EXISTING);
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
        Path parent = exportersFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    public static String generateIdForType(String type) {
        Objects.requireNonNull(type, "exporter type must not be null");
        return type.toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String generateId(ExporterRegistrationDto dto) {
        return generateIdForType(dto.getType());
    }
}
