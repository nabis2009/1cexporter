package com.onec.log.server.controller;

import com.onec.log.manager.ClstFolder;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.TemplateItem;
import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.AddClstFolderRequest;
import com.onec.log.server.dto.AddDirectExporterRequest;
import com.onec.log.server.dto.ExporterActionRequest;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.service.ExporterRegistryService;
import com.onec.log.server.service.StorageService;
import com.onec.log.server.validation.PathValidator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.onec.log.manager.ExporterKey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.jetbrains.annotations.Nullable;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api/exporters")
@Tag(name = "Exporters", description = "Exporter management API")
public class ExporterController {

    private static final Logger log = LoggerFactory.getLogger(ExporterController.class);
    private static final String TYPE_FOLDER = "folder";
    private static final String TYPE_DIRECT = "direct";
    private static final String STATUS_RUNNING = "RUNNING";
    private static final String RESPONSE_MESSAGE = "message";
    private static final String RESPONSE_REGISTRATION_ID = "registrationId";
    private static final String AUDIT_UPDATE_EXPORTER = "UPDATE_EXPORTER";
    private static final String AUDIT_DELETE_EXPORTER = "DELETE_EXPORTER";
    private static final String AUDIT_ADD_CLST_FOLDER = "ADD_CLST_FOLDER";
    private static final String AUDIT_ADD_DIRECT_EXPORTER = "ADD_DIRECT_EXPORTER";
    private static final String AUDIT_STOP_EXPORTER = "STOP_EXPORTER";
    private static final String AUDIT_START_EXPORTER = "START_EXPORTER";
    private static final String RESPONSE_PERSISTED = "persisted";

    private final Optional<ExportersManager> exportersManager;
    private final ExporterRegistryService registryService;
    private final StorageService storageService;
    private final AuditLogger auditLogger;

    public ExporterController(Optional<ExportersManager> exportersManager,
                              ExporterRegistryService registryService,
                              StorageService storageService,
                              AuditLogger auditLogger) {
        this.exportersManager = exportersManager;
        this.registryService = registryService;
        this.storageService = storageService;
        this.auditLogger = auditLogger;
    }

    @Operation(summary = "List all registered exporters")
    @GetMapping
    public List<ExporterRegistrationDto> list() {
        List<ExporterRegistrationDto> registrations = registryService.findAll();
        var activeKeys = exportersManager.map(ExportersManager::getActiveExporters)
                .orElse(Collections.emptySet());
        return registrations.stream()
                .map(reg -> reg.toBuilder()
                        .status(resolveStatus(reg, activeKeys))
                        .build())
                .toList();
    }

    @Operation(summary = "Get registered exporter by ID")
    @GetMapping("/{id}")
    public ResponseEntity<ExporterRegistrationDto> get(@PathVariable("id") String id) {
        return registryService.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @Operation(summary = "Update a registered exporter")
    @PutMapping("/{id}")
    public ResponseEntity<ExporterRegistrationDto> update(@PathVariable("id") String id,
                                                           @Valid @RequestBody ExporterRegistrationDto dto,
                                                           Principal principal,
                                                           HttpServletRequest httpRequest) {
        Optional<ExporterRegistrationDto> existing = registryService.findById(id);
        if (existing.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        validatePaths(dto);
        if (dto.getStorageIds() != null) {
            validateStoragesExist(dto.getStorageIds());
        }

        try {
            stopExporterForRegistration(existing.get());

            // Слияние с текущим состоянием идёт под замком реестра — иначе параллельный /stop,
            // успевший записать подавление после нашего findById, был бы затёрт этим сохранением.
            // Снимок «до» берётся там же, чтобы снятие подавлений считалось по фактической разнице,
            // а не по устаревшему списку.
            AtomicReference<ExporterRegistrationDto> before = new AtomicReference<>();
            ExporterRegistrationDto saved = registryService.updateAtomically(id, current -> {
                before.set(current);
                return dto.toBuilder()
                        .id(id)
                        .createdAt(current.getCreatedAt())
                        .suppressedKeys(retainSuppressedKeys(current.getSuppressedKeys(), dto.getStorageIds()))
                        .build();
            }).orElse(null);

            if (saved == null) {
                return ResponseEntity.notFound().build();
            }
            liftDroppedSuppressions(before.get(), saved);

            startExporterForRegistration(saved);

            auditLogger.logSuccess(principal, httpRequest, AUDIT_UPDATE_EXPORTER, id);
            return ResponseEntity.ok(saved);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            logFailureSafely(principal, httpRequest, AUDIT_UPDATE_EXPORTER, id, e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to update exporter");
        }
    }

    @Operation(summary = "Delete a registered exporter")
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable("id") String id,
                                       Principal principal,
                                       HttpServletRequest httpRequest) {
        Optional<ExporterRegistrationDto> existing = registryService.findById(id);
        if (existing.isEmpty()) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_DELETE_EXPORTER, id, "Not found");
            return ResponseEntity.notFound().build();
        }

        try {
            stopExporterForRegistration(existing.get());
            liftSuppressions(existing.get());
            registryService.delete(id);
            auditLogger.logSuccess(principal, httpRequest, AUDIT_DELETE_EXPORTER, id);
            return ResponseEntity.noContent().build();
        } catch (Exception e) {
            logFailureSafely(principal, httpRequest, AUDIT_DELETE_EXPORTER, id, e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to delete exporter");
        }
    }

    @Operation(summary = "Add cluster folder and start monitoring")
    @PostMapping("/folders")
    public ResponseEntity<Map<String, Object>> addClstFolder(@Valid @RequestBody AddClstFolderRequest request,
                                                              Principal principal,
                                                              HttpServletRequest httpRequest) {
        ExportersManager manager = requireManager();

        PathValidator.validate(request.folder())
                .ifPresent(error -> {
                    auditLogger.logFailure(principal, httpRequest, AUDIT_ADD_CLST_FOLDER,
                            request.folder(), "Invalid path: " + error);
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid path: " + error);
                });

        try {
            validateStoragesExist(request.storageIds());

            String mask = request.mask() != null && !request.mask().isBlank()
                    ? request.mask().trim() : ".*";
            String template = request.template() != null && !request.template().isBlank()
                    ? request.template().trim() : "[IBNAME]";

            ClstFolder clstFolder = new ClstFolder();
            clstFolder.setFolder(request.folder().trim());
            clstFolder.setTemplates(List.of(new TemplateItem(mask, template)));

            boolean enabled = resolveEnabled(request.enabled());

            int started = 0;
            if (enabled) {
                started = manager.addClstFolder(clstFolder, request.storageIds());
            }

            ExporterRegistrationDto registration = ExporterRegistrationDto.builder()
                    .type(TYPE_FOLDER)
                    .folder(request.folder().trim())
                    .mask(mask)
                    .template(template)
                    .storageIds(request.storageIds())
                    .enabled(enabled)
                    .status(enabled ? STATUS_RUNNING : "REGISTERED")
                    .createdAt(Instant.now())
                    .build();
            ExporterRegistrationDto saved = registryService.save(registration);

            auditLogger.logSuccess(principal, httpRequest, AUDIT_ADD_CLST_FOLDER, request.folder());
            return ResponseEntity.ok(Map.of(
                    RESPONSE_MESSAGE, enabled ? "Cluster folder added" : "Cluster folder registered (disabled)",
                    "exportersStarted", started,
                    RESPONSE_REGISTRATION_ID, saved.getId()
            ));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_ADD_CLST_FOLDER,
                    request.folder(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @Operation(summary = "Add direct exporter for a specific info base")
    @PostMapping("/direct")
    public ResponseEntity<Map<String, Object>> addDirectExporter(@Valid @RequestBody AddDirectExporterRequest request,
                                                                  Principal principal,
                                                                  HttpServletRequest httpRequest) {
        ExportersManager manager = requireManager();

        PathValidator.validate(request.path())
                .ifPresent(error -> {
                    auditLogger.logFailure(principal, httpRequest, AUDIT_ADD_DIRECT_EXPORTER,
                            request.path(), "Invalid path: " + error);
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid path: " + error);
                });

        try {
            validateStoragesExist(request.storageIds());

            boolean enabled = resolveEnabled(request.enabled());

            boolean started = false;
            if (enabled) {
                started = manager.addDirectExporter(request.path().trim(), request.name().trim(), request.storageIds());
            }

            ExporterRegistrationDto registration = ExporterRegistrationDto.builder()
                    .type(TYPE_DIRECT)
                    .path(request.path().trim())
                    .name(request.name().trim())
                    .storageIds(request.storageIds())
                    .enabled(enabled)
                    .status(started ? STATUS_RUNNING : "REGISTERED")
                    .createdAt(Instant.now())
                    .build();
            ExporterRegistrationDto saved = registryService.save(registration);

            auditLogger.logSuccess(principal, httpRequest, AUDIT_ADD_DIRECT_EXPORTER, request.path());

            if (started) {
                return ResponseEntity.ok(Map.of(
                        RESPONSE_MESSAGE, "Exporter started",
                        "started", true,
                        RESPONSE_REGISTRATION_ID, saved.getId()
                ));
            } else {
                String message = enabled ? "Exporter already running or log not found" : "Exporter registered (disabled)";
                return ResponseEntity.ok(Map.of(
                        RESPONSE_MESSAGE, message,
                        "started", false,
                        RESPONSE_REGISTRATION_ID, saved.getId()
                ));
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_ADD_DIRECT_EXPORTER,
                    request.path(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @Operation(summary = "Stop an exporter by key")
    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopExporter(@Valid @RequestBody ExporterActionRequest request,
                                                             Principal principal,
                                                             HttpServletRequest httpRequest) {
        ExportersManager manager = requireManager();

        try {
            // Подавление ставится ДО остановки: между stopExporterByKey и suppressExporter успевает
            // отработать тик ревайвала, и экспортёр поднялся бы обратно ещё в этом запросе.
            manager.suppressExporter(request.key());
            boolean stopped = manager.stopExporterByKey(request.key());
            boolean persisted = persistSuppression(request.key(), true);
            if (!persisted) {
                log.warn("Exporter {} stopped, but no registration owns this key "
                        + "(started from config.json?): the suppression will not survive a restart",
                        request.key());
            }

            if (stopped) {
                auditLogger.logSuccess(principal, httpRequest, AUDIT_STOP_EXPORTER, request.key());
                return ResponseEntity.ok(Map.of(RESPONSE_MESSAGE, "Exporter stopped",
                        "stopped", true, RESPONSE_PERSISTED, persisted));
            } else {
                auditLogger.logFailure(principal, httpRequest, AUDIT_STOP_EXPORTER,
                        request.key(), "Exporter not found");
                return ResponseEntity.ok(Map.of(RESPONSE_MESSAGE, "Exporter not found",
                        "stopped", false, RESPONSE_PERSISTED, persisted));
            }
        } catch (Exception e) {
            logFailureSafely(principal, httpRequest, AUDIT_STOP_EXPORTER, request.key(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to stop exporter");
        }
    }

    @Operation(summary = "Start a previously stopped exporter by key")
    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startExporter(@Valid @RequestBody ExporterActionRequest request,
                                                              Principal principal,
                                                              HttpServletRequest httpRequest) {
        ExportersManager manager = requireManager();
        String key = request.key();

        // Композитный ключ при подавленном пути не поднимаем: оператор остановил путь целиком, и
        // частичное снятие он не запрашивал — домысливать его молча нельзя.
        String path = ExporterKey.path(key);
        if (ExporterKey.isComposite(key) && manager.getSuppressedKeys().contains(path)) {
            String reason = "Exporters for path '" + path + "' are stopped as a whole; "
                    + "start '" + path + "' to resume all of them";
            auditLogger.logFailure(principal, httpRequest, AUDIT_START_EXPORTER, key, reason);
            throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
        }

        ExporterRegistrationDto registration = findRegistrationForKey(key).orElse(null);

        // Выключенную регистрацию не поднимаем. Иначе экспортёр работал бы сейчас и не поднялся
        // после рестарта: автостарт выключенные регистрации пропускает. Это то же расхождение
        // «работает сейчас / не переживёт рестарт», ради которого в ответе есть persisted, только
        // здесь оно исправимо одним PUT — поэтому честнее отказать, чем заводить второй полускрытый
        // режим. Ключ без регистрации сюда не попадает: у него состояния enabled просто нет.
        if (registration != null && Boolean.FALSE.equals(registration.getEnabled())) {
            String reason = "Registration '" + registration.getId() + "' is disabled; "
                    + "enable it first, otherwise the exporter will not come back after a restart";
            auditLogger.logFailure(principal, httpRequest, AUDIT_START_EXPORTER, key, reason);
            throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
        }

        try {
            boolean persisted = persistSuppression(key, false);
            int started = startByKey(manager, key, registration);
            if (!persisted) {
                log.warn("Exporter {} started, but no registration owns this key: "
                        + "the key stays suppressed nowhere and will follow the registry on restart", key);
            }

            auditLogger.logSuccess(principal, httpRequest, AUDIT_START_EXPORTER, key);
            return ResponseEntity.ok(Map.of(
                    RESPONSE_MESSAGE, started > 0 ? "Exporter started" : "No exporter started for this key",
                    "started", started > 0,
                    "exportersStarted", started,
                    RESPONSE_PERSISTED, persisted));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            logFailureSafely(principal, httpRequest, AUDIT_START_EXPORTER, key, e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to start exporter");
        }
    }

    /**
     * Поднимает экспортёры ровно по ключу.
     *
     * <p>Прямая регистрация идёт через {@code addDirectExporter}: watcher'а у неё нет, поэтому
     * искать инфобазу в привязках бессмысленно. Всё остальное — через {@code startExporterByKey},
     * который поднимает одну пару {@code (path, storageId)} и не пересоздаёт watcher.
     */
    private int startByKey(ExportersManager manager, String key, @Nullable ExporterRegistrationDto reg) {
        if (reg != null && TYPE_DIRECT.equals(reg.getType()) && reg.getPath() != null) {
            manager.resumeExporter(key);
            String storageId = ExporterKey.storageId(key);
            List<String> storageIds = storageId != null ? List.of(storageId) : reg.getStorageIds();
            return manager.addDirectExporter(reg.getPath(), reg.getName(), storageIds) ? 1 : 0;
        }
        return manager.startExporterByKey(key);
    }

    /**
     * Записывает или снимает подавление в регистрации, которой принадлежит ключ.
     *
     * @return {@code false}, если регистрации нет — тогда подавление живёт только в памяти
     *         (так бывает у экспортёров, поднятых из {@code config.json})
     */
    private boolean persistSuppression(String key, boolean suppress) {
        Optional<ExporterRegistrationDto> owner = findRegistrationForKey(key);
        if (owner.isEmpty()) {
            return false;
        }

        // Список пересчитывается из состояния, прочитанного под замком, а не из снимка, который
        // вернул findRegistrationForKey. Иначе два параллельных /stop по разным ключам одной
        // регистрации записали бы каждый свой список поверх чужого, и одно подавление потерялось бы
        // на диске — то есть экспортёр вернулся бы после рестарта, ровно тот дефект, который тут и
        // чинится. Снимок нужен только чтобы узнать, какой регистрации принадлежит ключ.
        return registryService.updateAtomically(owner.get().getId(),
                        current -> current.toBuilder()
                                .suppressedKeys(applySuppression(current.getSuppressedKeys(), key, suppress))
                                .build())
                .isPresent();
    }

    /** Чистый пересчёт списка подавленных ключей; выполняется под замком реестра. */
    private static List<String> applySuppression(@Nullable List<String> stored, String key, boolean suppress) {
        List<String> current = stored != null ? stored : List.of();
        if (suppress) {
            return current.contains(key)
                    ? List.copyOf(current)
                    : Stream.concat(current.stream(), Stream.of(key)).toList();
        }
        return current.stream().filter(entry -> !liftsSuppression(entry, key)).toList();
    }

    /**
     * Снимает ли запуск по ключу {@code requested} подавление, записанное как {@code stored}.
     *
     * <p>Зеркалит {@code ExportersManager.resumeExporter}: голый путь снимает и сам путь, и все его
     * композитные ключи; композитный ключ — только себя. Расхождение этих двух правил оставило бы
     * ключ подавленным на диске при снятом подавлении в памяти, и он вернулся бы после рестарта.
     */
    private static boolean liftsSuppression(String stored, String requested) {
        return ExporterKey.isComposite(requested)
                ? stored.equals(requested)
                : ExporterKey.path(stored).equals(requested);
    }

    /**
     * Находит регистрацию, которой принадлежит ключ экспортёра.
     *
     * <p>Для folder-регистраций сопоставление идёт по границе каталога и по <b>самой длинной</b>
     * совпавшей папке. Строковый {@code startsWith} сюда не годится: ключ из {@code /opt/cluster-bak}
     * попал бы в регистрацию {@code /opt/cluster}, и подавление уехало бы не туда — после рестарта
     * не поднялась бы невиновная инфобаза, а остановленная поднялась. Выбор самой длинной папки
     * нужен для вложенных регистраций ({@code /opt/cluster} и {@code /opt/cluster/prod} обе
     * корректно матчатся), иначе результат зависел бы от порядка записей в {@code exporters.json}.
     */
    private Optional<ExporterRegistrationDto> findRegistrationForKey(String key) {
        String path = ExporterKey.path(key);
        List<ExporterRegistrationDto> all = registryService.findAll();

        Optional<ExporterRegistrationDto> direct = all.stream()
                .filter(reg -> TYPE_DIRECT.equals(reg.getType()) && path.equals(reg.getPath()))
                .findFirst();
        if (direct.isPresent()) {
            return direct;
        }

        return all.stream()
                .filter(reg -> TYPE_FOLDER.equals(reg.getType()) && isUnderFolder(path, reg.getFolder()))
                .max(Comparator.comparingInt(reg -> reg.getFolder().length()));
    }

    /**
     * Лежит ли путь внутри папки с учётом границы каталога.
     *
     * <p>{@code Path.startsWith} сравнивает поэлементно, поэтому {@code /opt/cluster-bak} не
     * считается лежащим в {@code /opt/cluster} — в отличие от {@code String.startsWith}.
     */
    private static boolean isUnderFolder(@Nullable String path, @Nullable String folder) {
        if (path == null || folder == null) {
            return false;
        }
        try {
            return Path.of(path).normalize().startsWith(Path.of(folder).normalize());
        } catch (InvalidPathException e) {
            log.debug("Cannot compare path '{}' with folder '{}': {}", path, folder, e.getMessage());
            return false;
        }
    }

    private void startExporterForRegistration(ExporterRegistrationDto reg) {
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null || !Boolean.TRUE.equals(reg.getEnabled())) {
            return;
        }

        try {
            if (TYPE_FOLDER.equals(reg.getType())) {
                ClstFolder clstFolder = new ClstFolder();
                clstFolder.setFolder(reg.getFolder());
                String mask = reg.getMask() != null ? reg.getMask() : ".*";
                String template = reg.getTemplate() != null ? reg.getTemplate() : "[IBNAME]";
                clstFolder.setTemplates(List.of(new TemplateItem(mask, template)));
                manager.addClstFolder(clstFolder, reg.getStorageIds(), reg.getId());
            } else if (TYPE_DIRECT.equals(reg.getType())) {
                manager.addDirectExporter(reg.getPath(), reg.getName(), reg.getStorageIds());
            }
            registryService.updateStatus(reg.getId(), STATUS_RUNNING);
        } catch (Exception e) {
            log.warn("Failed to start exporter for registration: id={}", reg.getId(), e);
            registryService.updateStatus(reg.getId(), "ERROR");
        }
    }

    private void stopExporterForRegistration(ExporterRegistrationDto reg) {
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null) {
            return;
        }

        if (TYPE_DIRECT.equals(reg.getType()) && reg.getPath() != null) {
            manager.stopExporterByKey(reg.getPath());
        } else if (TYPE_FOLDER.equals(reg.getType())) {
            if (reg.getId() != null) {
                manager.removeClstFolder(reg.getId());
            } else if (reg.getFolder() != null) {
                manager.getActiveExporters().stream()
                        .filter(key -> isUnderFolder(ExporterKey.path(key), reg.getFolder()))
                        .forEach(manager::stopExporterByKey);
            }
        }
    }

    /**
     * Оставляет из подавленных ключей только те, чей storageId всё ещё привязан к регистрации.
     *
     * <p>Ключ содержит storageId; если обновление убрало storage из регистрации, ключ остался бы в
     * {@code exporters.json} навсегда — мёртвая запись, которая молча выстрелит, когда storage
     * вернут с тем же id.
     *
     * <p>Подавление берётся из сохранённой регистрации, а не из тела запроса: им управляют
     * {@code /stop} и {@code /start}, и PUT не должен быть третьим способом его поставить.
     *
     * <p>Метод чистый: он выполняется под замком реестра, поэтому снятие подавления в менеджере
     * отсюда убрано — этим занимается {@link #liftDroppedSuppressions} уже после записи.
     */
    private static List<String> retainSuppressedKeys(@Nullable List<String> current,
                                                     @Nullable List<String> storageIds) {
        if (current == null || current.isEmpty()) {
            return List.of();
        }
        if (storageIds == null) {
            return List.copyOf(current);
        }

        return current.stream()
                .filter(key -> !ExporterKey.isComposite(key) || storageIds.contains(ExporterKey.storageId(key)))
                .toList();
    }

    /**
     * Снимает в менеджере подавление ключей, которые обновление выбросило из регистрации.
     *
     * <p>Иначе подавление пережило бы файл только в памяти: на диске ключа уже нет, а старт он всё
     * ещё запрещает — до ближайшего рестарта, после которого запрет пропал бы сам. Разница считается
     * по состоянию «до», прочитанному под тем же замком, что и запись.
     */
    private void liftDroppedSuppressions(ExporterRegistrationDto before, ExporterRegistrationDto saved) {
        List<String> previous = before.getSuppressedKeys();
        if (previous == null || previous.isEmpty()) {
            return;
        }
        List<String> retained = saved.getSuppressedKeys() != null ? saved.getSuppressedKeys() : List.of();

        previous.stream()
                .filter(key -> !retained.contains(key))
                .forEach(key -> {
                    exportersManager.ifPresent(manager -> manager.resumeExporter(key));
                    log.info("Dropped suppressed key {} from registration {}: its storage is no longer bound",
                            key, saved.getId());
                });
    }

    /** Снимает подавление ключей удаляемой регистрации: хранить их больше негде и незачем. */
    private void liftSuppressions(ExporterRegistrationDto reg) {
        List<String> keys = reg.getSuppressedKeys();
        if (keys == null || keys.isEmpty()) {
            return;
        }
        exportersManager.ifPresent(manager -> keys.forEach(manager::resumeExporter));
    }

    private void validatePaths(ExporterRegistrationDto dto) {
        if (TYPE_FOLDER.equals(dto.getType()) && dto.getFolder() != null) {
            PathValidator.validate(dto.getFolder())
                    .ifPresent(error -> {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                "Invalid folder path: " + error);
                    });
        }
        if (TYPE_DIRECT.equals(dto.getType()) && dto.getPath() != null) {
            PathValidator.validate(dto.getPath())
                    .ifPresent(error -> {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                "Invalid path: " + error);
                    });
        }
    }

    private static boolean isActive(ExporterRegistrationDto reg, Set<String> activeKeys) {
        if (TYPE_DIRECT.equals(reg.getType()) && reg.getPath() != null) {
            return activeKeys.stream()
                    .anyMatch(key -> ExporterKey.path(key).equals(reg.getPath()));
        }
        if (TYPE_FOLDER.equals(reg.getType()) && reg.getFolder() != null) {
            return activeKeys.stream()
                    .anyMatch(key -> isUnderFolder(ExporterKey.path(key), reg.getFolder()));
        }
        return false;
    }

    private ExportersManager requireManager() {
        return exportersManager.orElseThrow(() ->
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ExportersManager is not available"));
    }

    private static String resolveStatus(ExporterRegistrationDto reg, Set<String> activeKeys) {
        if (!Boolean.TRUE.equals(reg.getEnabled())) {
            return "DISABLED";
        }
        return isActive(reg, activeKeys) ? STATUS_RUNNING : reg.getStatus();
    }

    private static boolean resolveEnabled(Boolean enabled) {
        return enabled == null || enabled;
    }

    private void logFailureSafely(Principal principal, HttpServletRequest httpRequest,
                                  String action, String target, String reason) {
        try {
            auditLogger.logFailure(principal, httpRequest, action, target, reason);
        } catch (Exception _) {
            // Prevent audit logging failure from masking the original exception
        }
    }

    private void validateStoragesExist(List<String> storageIds) {
        if (storageIds == null) {
            return;
        }
        for (String storageId : storageIds) {
            if (storageService.findById(storageId).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Storage not found: " + storageId);
            }
        }
    }
}
