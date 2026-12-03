package com.onec.log.server.controller;

import com.onec.log.manager.ClstFolder;
import com.onec.log.manager.DirectStartResult;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.TemplateItem;
import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.AddClstFolderRequest;
import com.onec.log.server.dto.AddDirectExporterRequest;
import com.onec.log.server.dto.ExporterActionRequest;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.dto.ExporterRegistrationResponse;
import com.onec.log.server.service.ExporterRegistryService;
import com.onec.log.server.service.RegistrationLaunchFailureStore;
import com.onec.log.server.service.RegistrationOwnership;
import com.onec.log.server.service.RegistrationStatusService;
import com.onec.log.server.service.StorageService;
import com.onec.log.server.validation.PathValidator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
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

import java.security.Principal;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_ERROR;
import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_REGISTERED;
import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_RUNNING;
import static com.onec.log.server.dto.ExporterRegistrationDto.TYPE_DIRECT;
import static com.onec.log.server.dto.ExporterRegistrationDto.TYPE_FOLDER;

@RestController
@RequestMapping("/api/exporters")
@Tag(name = "Exporters", description = "Exporter management API")
public class ExporterController {

    private static final Logger log = LoggerFactory.getLogger(ExporterController.class);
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
    private final RegistrationStatusService registrationStatusService;
    private final StorageService storageService;
    private final AuditLogger auditLogger;
    private final RegistrationLaunchFailureStore launchFailureStore;

    @Autowired
    public ExporterController(Optional<ExportersManager> exportersManager,
                              ExporterRegistryService registryService,
                              RegistrationStatusService registrationStatusService,
                              StorageService storageService,
                              AuditLogger auditLogger,
                              RegistrationLaunchFailureStore launchFailureStore) {
        this.exportersManager = exportersManager;
        this.registryService = registryService;
        this.registrationStatusService = registrationStatusService;
        this.storageService = storageService;
        this.auditLogger = auditLogger;
        this.launchFailureStore = Objects.requireNonNull(launchFailureStore, "launchFailureStore must not be null");
    }

    public ExporterController(Optional<ExportersManager> exportersManager,
                              ExporterRegistryService registryService,
                              RegistrationStatusService registrationStatusService,
                              StorageService storageService,
                              AuditLogger auditLogger) {
        this(exportersManager, registryService, registrationStatusService, storageService,
                auditLogger, new RegistrationLaunchFailureStore());
    }

    /**
     * Регистрации с выведенным статусом и отказами их экспортёров.
     *
     * <p>Ответ — {@link ExporterRegistrationResponse}, а не хранимый DTO: статус здесь сводка
     * состояния экспортёров, а причина отказа в {@code exporters.json} попадать не должна (ADR-0004).
     */
    @Operation(summary = "List all registered exporters")
    @GetMapping
    public List<ExporterRegistrationResponse> list() {
        return registrationStatusService.describeAll();
    }

    /** Одна регистрация — в том же представлении, что и список: у ресурса оно одно. */
    @Operation(summary = "Get registered exporter by ID")
    @GetMapping("/{id}")
    public ResponseEntity<ExporterRegistrationResponse> get(@PathVariable("id") String id) {
        return registrationStatusService.describe(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * Обновляет регистрацию.
     *
     * <p>Тело привязывается к хранимому DTO, поэтому наблюдение из ответа — {@code failures} — сюда
     * не доезжает. {@code status} из тела не берётся: его выводит сервер, и клиент, вернувший
     * полученное обратно, иначе записал бы в файл сводку — в том числе {@code ERROR}, который потом
     * всплыл бы запасным значением уже без причины.
     */
    @Operation(summary = "Update a registered exporter")
    @PutMapping("/{id}")
    public ResponseEntity<ExporterRegistrationResponse> update(@PathVariable("id") String id,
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
                        .status(current.getStatus())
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
            return get(id);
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
            registryService.delete(id);
            launchFailureStore.clearFailure(id);
            liftSuppressions(existing.get());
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
            String registrationId = ExporterRegistryService.generateIdForType(TYPE_FOLDER);

            int started = 0;
            if (enabled) {
                started = manager.addClstFolder(clstFolder, request.storageIds(), registrationId);
            }

            ExporterRegistrationDto registration = ExporterRegistrationDto.builder()
                    .id(registrationId)
                    .type(TYPE_FOLDER)
                    .folder(request.folder().trim())
                    .mask(mask)
                    .template(template)
                    .storageIds(request.storageIds())
                    .enabled(enabled)
                    .status(enabled ? STATUS_RUNNING : STATUS_REGISTERED)
                    .createdAt(Instant.now())
                    .build();
            ExporterRegistrationDto saved;
            try {
                saved = registryService.save(registration);
            } catch (RuntimeException e) {
                if (enabled) {
                    manager.removeClstFolder(registrationId);
                }
                throw e;
            }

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

            DirectStartResult startResult = null;
            if (enabled) {
                startResult = manager.addDirectExporterWithOutcome(
                        request.path().trim(), request.name().trim(), request.storageIds());
            }
            boolean started = startResult != null && startResult.started();

            ExporterRegistrationDto registration = ExporterRegistrationDto.builder()
                    .type(TYPE_DIRECT)
                    .path(request.path().trim())
                    .name(request.name().trim())
                    .storageIds(request.storageIds())
                    .enabled(enabled)
                    .status(started ? STATUS_RUNNING : STATUS_REGISTERED)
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
            } else if (!enabled) {
                return ResponseEntity.ok(Map.of(
                        RESPONSE_MESSAGE, "Exporter registered (disabled)",
                        "started", false,
                        "reason", "DISABLED",
                        RESPONSE_REGISTRATION_ID, saved.getId()
                ));
            } else {
                DirectStartResult.Outcome outcome = startResult != null
                        ? startResult.primaryOutcome()
                        : DirectStartResult.Outcome.EXECUTOR_UNAVAILABLE;
                return ResponseEntity.ok(Map.of(
                        RESPONSE_MESSAGE, directStartRefusalMessage(outcome),
                        "started", false,
                        "reason", outcome.name(),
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

        List<ExporterRegistrationDto> registrations = findRegistrationsForKey(key);

        // Выключенную регистрацию не поднимаем. Иначе экспортёр работал бы сейчас и не поднялся
        // после рестарта: автостарт выключенные регистрации пропускает. Для голого пути проверяем
        // все покрывающие его регистрации — отказываем, если выключена хотя бы одна, чтобы исход
        // не зависел от порядка записей в реестре (#102). Ключ без регистрации сюда не попадает:
        // у него состояния enabled просто нет.
        Optional<ExporterRegistrationDto> disabled = registrations.stream()
                .filter(reg -> Boolean.FALSE.equals(reg.getEnabled()))
                .findFirst();
        if (disabled.isPresent()) {
            String reason = "Registration '" + disabled.get().getId() + "' is disabled; "
                    + "enable it first, otherwise the exporter will not come back after a restart";
            auditLogger.logFailure(principal, httpRequest, AUDIT_START_EXPORTER, key, reason);
            throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
        }

        try {
            boolean persisted = persistSuppression(key, false);
            // Явный старт — намерение оператора повторить сейчас: пауза повторной попытки снимается
            // до подъёма, иначе экспортёр, чей цикл вышел, так и не поднялся бы до её конца. Здесь, а
            // не только в startExporterByKey: прямая регистрация идёт мимо него, а число ускоренных
            // повторов нужно ответу — живой цикл, ждущий паузу, нового цикла не получает, он
            // просыпается сам, и ответ обязан это сказать, а не «ничего не запущено». Отдельным полем,
            // а не только текстом: UI по started:false рисует ошибку, а текст сообщения клиенту
            // разбирать не положено.
            int broughtForward = manager.bringRetryForward(key);
            int started = startByKey(manager, key, registrations);
            if (!persisted) {
                log.warn("Exporter {} started, but no registration owns this key: "
                        + "the key stays suppressed nowhere and will follow the registry on restart", key);
            }

            auditLogger.logSuccess(principal, httpRequest, AUDIT_START_EXPORTER, key);
            return ResponseEntity.ok(Map.of(
                    RESPONSE_MESSAGE, startMessage(started, broughtForward),
                    "started", started > 0,
                    "exportersStarted", started,
                    "retryBroughtForward", broughtForward > 0,
                    RESPONSE_PERSISTED, persisted));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            logFailureSafely(principal, httpRequest, AUDIT_START_EXPORTER, key, e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to start exporter");
        }
    }

    private static String directStartRefusalMessage(DirectStartResult.Outcome outcome) {
        return switch (outcome) {
            case LOG_NOT_FOUND -> "Event log file (1Cv8.lgf) not found at the specified path";
            case ALREADY_RUNNING -> "Exporter is already running";
            case SUPPRESSED -> "Exporter is stopped manually; start it explicitly to resume";
            case RETRY_PAUSED -> "Exporter is waiting for its retry pause; start it explicitly to retry now";
            case BINDING_CONFLICT -> "Another exporter is already bound to this database and storage";
            case EXECUTOR_UNAVAILABLE -> "Exporter executor is not available";
            case STARTED -> "Exporter started";
        };
    }

    private static String startMessage(int started, int broughtForward) {
        if (started > 0) {
            return "Exporter started";
        }
        return broughtForward > 0
                ? "Exporter was waiting for its retry pause; the retry was brought forward"
                : "No exporter started for this key";
    }

    /**
     * Поднимает экспортёры ровно по ключу.
     *
     * <p>Прямые регистрации идут через {@code addDirectExporter}: watcher'а у них нет, поэтому
     * искать инфобазу в привязках бессмысленно. Всё остальное — через {@code startExporterByKey},
     * который поднимает пару {@code (path, storageId)} или все привязки пути и не пересоздаёт
     * watcher. При голом пути в области могут оказаться и прямые, и папочные регистрации —
     * поднимаются обе ветки.
     */
    private int startByKey(ExportersManager manager, String key, List<ExporterRegistrationDto> registrations) {
        List<ExporterRegistrationDto> directRegs = registrations.stream()
                .filter(reg -> TYPE_DIRECT.equals(reg.getType()) && reg.getPath() != null)
                .toList();
        boolean hasNonDirect = registrations.isEmpty() || directRegs.size() < registrations.size();

        int started = 0;
        if (!directRegs.isEmpty()) {
            manager.resumeExporter(key);
            String storageId = ExporterKey.storageId(key);
            for (ExporterRegistrationDto reg : directRegs) {
                List<String> storageIds = storageId != null ? List.of(storageId) : reg.getStorageIds();
                if (manager.addDirectExporter(reg.getPath(), reg.getName(), storageIds)) {
                    launchFailureStore.clearFailure(reg.getId());
                    started++;
                }
            }
        }
        if (hasNonDirect) {
            started += manager.startExporterByKey(key);
        }
        return started;
    }

    /**
     * Записывает или снимает подавление во всех регистрациях области ключа (#102).
     *
     * <p>Для композитного ключа владелец не больше одного; для голого пути подавление пишется в
     * каждую регистрацию, владеющую хотя бы одним экспортёром пути, и снимается из каждой такой
     * регистрации (плюс из любых других, где остался покрываемый ключ).
     *
     * @return {@code false}, если ключ не принадлежит ни одной регистрации — тогда подавление живёт
     *         только в памяти (так бывает у экспортёров, поднятых из {@code config.json})
     */
    private boolean persistSuppression(String key, boolean suppress) {
        List<ExporterRegistrationDto> all = registryService.findAll();
        List<ExporterRegistrationDto> owners = RegistrationOwnership.ownersOf(key, all);
        Set<String> targetIds = new LinkedHashSet<>();
        owners.forEach(owner -> targetIds.add(owner.getId()));

        if (!suppress) {
            for (ExporterRegistrationDto reg : all) {
                if (reg.getSuppressedKeys() != null
                        && reg.getSuppressedKeys().stream().anyMatch(entry -> ExporterKey.covers(key, entry))) {
                    targetIds.add(reg.getId());
                }
            }
        }

        if (targetIds.isEmpty()) {
            return false;
        }

        // Список пересчитывается из состояния, прочитанного под замком, а не из снимка, который
        // вернул findAll. Иначе два параллельных /stop по разным ключам одной регистрации записали
        // бы каждый свой список поверх чужого, и одно подавление потерялось бы на диске.
        boolean persisted = false;
        for (String id : targetIds) {
            if (registryService.updateAtomically(id,
                    current -> current.toBuilder()
                            .suppressedKeys(applySuppression(current.getSuppressedKeys(), key, suppress))
                            .build()).isPresent()) {
                persisted = true;
            }
        }
        return persisted;
    }

    /** Чистый пересчёт списка подавленных ключей; выполняется под замком реестра. */
    private static List<String> applySuppression(@Nullable List<String> stored, String key, boolean suppress) {
        List<String> current = stored != null ? stored : List.of();
        if (suppress) {
            return current.contains(key)
                    ? List.copyOf(current)
                    : Stream.concat(current.stream(), Stream.of(key)).toList();
        }
        // То же правило, что у ExportersManager.resumeExporter, — одним кодом, а не зеркалом:
        // голый путь снимает и сам путь, и все его композитные ключи, композитный ключ — только
        // себя. Расхождение оставило бы ключ подавленным на диске при снятом подавлении в памяти,
        // и он вернулся бы после рестарта.
        return current.stream().filter(entry -> !ExporterKey.covers(key, entry)).toList();
    }

    /** Все регистрации, попадающие в область ключа, — по правилу {@link RegistrationOwnership#ownersOf}. */
    private List<ExporterRegistrationDto> findRegistrationsForKey(String key) {
        return RegistrationOwnership.ownersOf(key, registryService.findAll());
    }

    private void startExporterForRegistration(ExporterRegistrationDto reg) {
        if (!Boolean.TRUE.equals(reg.getEnabled())) {
            launchFailureStore.clearFailure(reg.getId());
            return;
        }
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null) {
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
        } catch (Exception e) {
            log.warn("Failed to start exporter for registration: id={}", reg.getId(), e);
            String target = TYPE_FOLDER.equals(reg.getType())
                    ? reg.getFolder()
                    : (reg.getName() != null ? reg.getName() : reg.getPath());
            launchFailureStore.recordFailure(reg.getId(), target, reg.getStorageIds(), e);
            updateStatusSafely(reg.getId(), STATUS_ERROR);
            return;
        }
        launchFailureStore.clearFailure(reg.getId());
        updateStatusSafely(reg.getId(), STATUS_RUNNING);
    }

    private void updateStatusSafely(String id, String status) {
        try {
            registryService.updateStatus(id, status);
        } catch (RuntimeException e) {
            log.warn("Failed to persist status {} for registration {}: {}", status, id, e.getMessage());
        }
    }

    private void stopExporterForRegistration(ExporterRegistrationDto reg) {
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null) {
            return;
        }

        // Регистрация сюда приходит из реестра, а у записи реестра идентификатор есть всегда: save его
        // выдаёт, загрузка файла записи без него пропускает. Поэтому папка снимается по тегу.
        //
        // Прямая регистрация гасится строго по парам (path, storageId) из её storageIds, чтобы PUT
        // и DELETE не останавливали экспортёры других регистраций на том же пути (#100). Голый путь
        // остаётся только для старых записей без хранилищ.
        if (TYPE_DIRECT.equals(reg.getType()) && reg.getPath() != null) {
            List<String> storageIds = reg.getStorageIds();
            if (storageIds == null || storageIds.isEmpty()) {
                manager.stopExporterByKey(reg.getPath());
            } else {
                storageIds.stream()
                        .filter(Objects::nonNull)
                        .distinct()
                        .forEach(storageId -> manager.stopExporterByKey(
                                new ExporterKey(reg.getPath(), storageId).toKey()));
            }
        } else if (TYPE_FOLDER.equals(reg.getType())) {
            manager.removeClstFolder(reg.getId());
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

    /**
     * Снимает в менеджере подавление ключей удаляемой регистрации, если их больше не держит ни одна
     * другая регистрация.
     *
     * <p>Голый путь, записанный при {@code /stop} в несколько регистраций (#102), не должен
     * сниматься в памяти при удалении одной из них: оставшиеся регистрации продолжают держать
     * запрет для своих экспортёров.
     */
    private void liftSuppressions(ExporterRegistrationDto reg) {
        List<String> keys = reg.getSuppressedKeys();
        if (keys == null || keys.isEmpty()) {
            return;
        }
        List<ExporterRegistrationDto> remaining = registryService.findAll();
        exportersManager.ifPresent(manager -> keys.forEach(key -> {
            if (isStillSuppressed(key, reg.getId(), remaining)) {
                return;
            }
            manager.resumeExporter(key);
            // Если удаляемый ключ — голый путь, resumeExporter снял в памяти и более узкие
            // композитные ключи этого пути; восстанавливаем те, которые ещё держат выжившие регистрации.
            if (!ExporterKey.isComposite(key)) {
                remaining.stream()
                        .filter(other -> !Objects.equals(other.getId(), reg.getId()))
                        .map(ExporterRegistrationDto::getSuppressedKeys)
                        .filter(Objects::nonNull)
                        .flatMap(List::stream)
                        .filter(otherKey -> ExporterKey.covers(key, otherKey))
                        .forEach(manager::suppressExporter);
            }
        }));
    }

    private static boolean isStillSuppressed(String key,
                                             String excludedRegistrationId,
                                             Collection<ExporterRegistrationDto> registrations) {
        return registrations.stream()
                .filter(other -> !Objects.equals(other.getId(), excludedRegistrationId))
                .map(ExporterRegistrationDto::getSuppressedKeys)
                .filter(Objects::nonNull)
                .anyMatch(otherKeys -> otherKeys.contains(key));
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

    private ExportersManager requireManager() {
        return exportersManager.orElseThrow(() ->
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ExportersManager is not available"));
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
