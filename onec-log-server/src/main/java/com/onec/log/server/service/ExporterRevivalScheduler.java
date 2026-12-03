package com.onec.log.server.service;

import com.onec.log.manager.ClstFolder;
import com.onec.log.manager.ExporterKey;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.TemplateItem;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.starter.OnecLogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_RUNNING;
import static com.onec.log.server.dto.ExporterRegistrationDto.TYPE_DIRECT;
import static com.onec.log.server.dto.ExporterRegistrationDto.TYPE_FOLDER;

/**
 * Periodically checks for dead exporters and missing folder watchers and restarts them.
 *
 * <p>Exporters may exit their lifecycle loop due to transient errors
 * ({@code ConfigurationException}, {@code InterruptedException}).
 * Folder registrations whose directory was not mounted at startup fail synchronously before a
 * watcher is created (#97). Once exited or failed at startup, neither restarts without external
 * intervention. This scheduler provides that intervention.
 *
 * <p>Direct revival deliberately does <b>not</b> call {@code registryService.updateStatus} (#96):
 * {@code addDirectExporter} returns {@code true} as soon as the task is submitted, before the
 * storage is created, so writing {@code RUNNING} to {@code exporters.json} both rewrote the file
 * under the write lock every tick for a failing exporter and persisted a stale observation
 * (ADR-0004).
 */
@Component
public class ExporterRevivalScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExporterRevivalScheduler.class);

    private final ExporterRegistryService registryService;
    private final Optional<ExportersManager> exportersManager;
    private final OnecLogProperties properties;
    private final RegistrationLaunchFailureStore launchFailureStore;

    @Autowired
    ExporterRevivalScheduler(ExporterRegistryService registryService,
                             Optional<ExportersManager> exportersManager,
                             OnecLogProperties properties,
                             RegistrationLaunchFailureStore launchFailureStore) {
        this.registryService = registryService;
        this.exportersManager = exportersManager;
        this.properties = properties;
        this.launchFailureStore = Objects.requireNonNull(launchFailureStore, "launchFailureStore must not be null");
    }

    ExporterRevivalScheduler(ExporterRegistryService registryService,
                             Optional<ExportersManager> exportersManager,
                             OnecLogProperties properties) {
        this(registryService, exportersManager, properties, new RegistrationLaunchFailureStore());
    }

    @Scheduled(fixedDelayString = "${onec.log.server.exporter-revival-interval-ms:60000}",
               initialDelayString = "${onec.log.server.exporter-revival-interval-ms:60000}")
    void reviveDeadExporters() {
        if (properties.getServer().getExporterRevivalIntervalMs() == 0) {
            return;
        }

        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null || !manager.isRunning()) {
            return;
        }

        List<ExporterRegistrationDto> registrations = registryService.findAll();

        Set<String> enabledIds = registrations.stream()
                .filter(reg -> Boolean.TRUE.equals(reg.getEnabled()))
                .map(ExporterRegistrationDto::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        launchFailureStore.retainOnly(enabledIds);

        Set<String> disabledTags = registrations.stream()
                .filter(reg -> !Boolean.TRUE.equals(reg.getEnabled()))
                .map(ExporterRegistrationDto::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        int revivedFolders = reviveMissingFolderWatchers(manager, registrations);

        int revivedFromWatchers = manager.reviveExporters(disabledTags);

        int revivedDirect = reviveDirectExporters(manager, registrations);

        int total = revivedFolders + revivedFromWatchers + revivedDirect;
        if (total > 0) {
            log.info("Exporter revival: {} restarted (folders: {}, watchers: {}, direct: {})",
                    total, revivedFolders, revivedFromWatchers, revivedDirect);
        } else {
            log.debug("Exporter revival: all exporters healthy");
        }
    }

    /**
     * Снимает паузы повторной попытки у отказавших экспортёров сохранённого хранилища и сразу
     * поднимает те из них, чей цикл вышел, не дожидаясь следующего тика ревайвала (#106).
     */
    @EventListener
    void onStorageSaved(StorageSavedEvent event) {
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null || !manager.isRunning()) {
            return;
        }
        try {
            manager.bringRetryForwardForStorage(event.storageId());
            reviveExitedExporters(manager);
        } catch (Exception e) {
            log.error("Failed to wake exporters after saving storage '{}'", event.storageId(), e);
        }
    }

    /**
     * После сохранения {@code config.json} с включённым экспортом сразу поднимает экспортёры с
     * вышедшим циклом (паузы уже сняты внутри {@code ExportersManager.applyConfigurationChanges})
     * (#106).
     */
    @EventListener
    void onConfigSaved(ConfigSavedEvent event) {
        if (!event.exportEnabled()) {
            return;
        }
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null || !manager.isRunning()) {
            return;
        }
        try {
            reviveExitedExporters(manager);
        } catch (Exception e) {
            log.error("Failed to revive exited exporters after saving configuration", e);
        }
    }

    private void reviveExitedExporters(ExportersManager manager) {
        List<ExporterRegistrationDto> registrations = registryService.findAll();
        Set<String> disabledTags = registrations.stream()
                .filter(reg -> !Boolean.TRUE.equals(reg.getEnabled()))
                .map(ExporterRegistrationDto::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        int revivedFromWatchers = manager.reviveExporters(disabledTags);
        int revivedDirect = reviveDirectExporters(manager, registrations);
        int total = revivedFromWatchers + revivedDirect;
        if (total > 0) {
            log.info("Revived {} exporter(s) after configuration update (watchers: {}, direct: {})",
                    total, revivedFromWatchers, revivedDirect);
        }
    }

    /**
     * Retries enabled folder registrations that do not currently have an active watcher in the
     * manager (for example, when the cluster directory was unavailable at startup — #97).
     */
    private int reviveMissingFolderWatchers(ExportersManager manager,
                                            List<ExporterRegistrationDto> registrations) {
        int revived = 0;
        for (ExporterRegistrationDto reg : registrations) {
            if (!isRevivableFolder(reg) || manager.hasClstFolder(reg.getId())) {
                continue;
            }
            int started;
            try {
                ClstFolder clstFolder = new ClstFolder();
                clstFolder.setFolder(reg.getFolder());
                String mask = reg.getMask() != null ? reg.getMask() : ".*";
                String template = reg.getTemplate() != null ? reg.getTemplate() : "[IBNAME]";
                clstFolder.setTemplates(List.of(new TemplateItem(mask, template)));

                started = manager.addClstFolder(clstFolder, reg.getStorageIds(), reg.getId());
            } catch (Exception e) {
                if (isStillActiveFolderRegistration(reg)) {
                    boolean changed = launchFailureStore.recordFailure(
                            reg.getId(), reg.getFolder(), reg.getStorageIds(), e);
                    if (changed) {
                        log.warn("Failed to revive folder watcher '{}' (registration: {}): {}",
                                reg.getFolder(), reg.getId(), e.getMessage());
                    } else {
                        log.debug("Folder watcher '{}' (registration: {}) still unavailable: {}",
                                reg.getFolder(), reg.getId(), e.getMessage());
                    }
                } else {
                    launchFailureStore.clearFailure(reg.getId());
                }
                continue;
            }

            if (!isStillActiveFolderRegistration(reg)) {
                // Concurrent DELETE/PUT disabled or removed the registration after findAll() snapshot:
                // undo the watcher so we do not leak an orphaned watcher or stale status.
                manager.removeClstFolder(reg.getId());
                launchFailureStore.clearFailure(reg.getId());
                continue;
            }

            launchFailureStore.clearFailure(reg.getId());
            // Kept outside the launch try/catch: a PersistenceException from exporters.json must not
            // mark an already-running watcher as a permanently un-clearable launch failure.
            updateStatusSafely(reg.getId(), STATUS_RUNNING);
            log.info("Revived folder watcher '{}' (registration: {}): {} info base(s) discovered",
                    reg.getFolder(), reg.getId(), started);
            revived++;
        }
        return revived;
    }

    private boolean isStillActiveFolderRegistration(ExporterRegistrationDto snapshot) {
        return registryService.findById(snapshot.getId())
                .filter(current -> Boolean.TRUE.equals(current.getEnabled()))
                .filter(current -> TYPE_FOLDER.equals(current.getType()))
                .filter(current -> Objects.equals(current.getFolder(), snapshot.getFolder()))
                .isPresent();
    }

    private void updateStatusSafely(String id, String status) {
        try {
            registryService.updateStatus(id, status);
        } catch (RuntimeException e) {
            log.warn("Failed to persist status {} for registration {}: {}", status, id, e.getMessage());
        }
    }

    private int reviveDirectExporters(ExportersManager manager,
                                      List<ExporterRegistrationDto> registrations) {
        Set<String> activeKeys = manager.getActiveExporters();

        int revived = 0;
        for (ExporterRegistrationDto reg : registrations) {
            if (reviveDirectExporter(manager, activeKeys, reg)) {
                revived++;
            }
        }
        return revived;
    }

    /** Restarts a single direct exporter if eligible and not already running. Returns whether it started. */
    private boolean reviveDirectExporter(ExportersManager manager, Set<String> activeKeys,
                                         ExporterRegistrationDto reg) {
        if (!isRevivableDirect(reg) || isAlreadyActive(activeKeys, reg)) {
            return false;
        }
        try {
            boolean started = manager.addDirectExporter(
                    reg.getPath(), reg.getName(), reg.getStorageIds());
            if (started) {
                launchFailureStore.clearFailure(reg.getId());
                log.info("Revived direct exporter '{}' (path: {})",
                        reg.getName(), reg.getPath());
            }
            return started;
        } catch (Exception e) {
            log.warn("Failed to revive direct exporter '{}': {}",
                    reg.getName(), e.getMessage());
            return false;
        }
    }

    private boolean isRevivableFolder(ExporterRegistrationDto reg) {
        return TYPE_FOLDER.equals(reg.getType())
                && Boolean.TRUE.equals(reg.getEnabled())
                && reg.getId() != null
                && reg.getStorageIds() != null && !reg.getStorageIds().isEmpty()
                && reg.getFolder() != null && !reg.getFolder().isBlank();
    }

    /** A direct, enabled registration with a path and at least one storage id is eligible for revival. */
    private boolean isRevivableDirect(ExporterRegistrationDto reg) {
        return TYPE_DIRECT.equals(reg.getType())
                && Boolean.TRUE.equals(reg.getEnabled())
                && reg.getStorageIds() != null && !reg.getStorageIds().isEmpty()
                && reg.getPath() != null;
    }

    /** True when the path itself or any of its storage-qualified keys is already running. */
    private boolean isAlreadyActive(Set<String> activeKeys, ExporterRegistrationDto reg) {
        boolean alreadyActive = reg.getStorageIds().stream()
                .anyMatch(sid -> activeKeys.contains(new ExporterKey(reg.getPath(), sid).toKey()));
        return alreadyActive || activeKeys.contains(reg.getPath());
    }
}
