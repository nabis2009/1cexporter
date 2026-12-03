package com.onec.log.server.service;

import com.onec.log.manager.ClstFolder;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.TemplateItem;
import com.onec.log.server.dto.ExporterRegistrationDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_ERROR;
import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_NO_STORAGE;
import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_REGISTERED;
import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_RUNNING;
import static com.onec.log.server.dto.ExporterRegistrationDto.TYPE_DIRECT;
import static com.onec.log.server.dto.ExporterRegistrationDto.TYPE_FOLDER;

/**
 * Starts previously registered exporters on application startup.
 *
 * <p>Runs after all beans are initialized, reads persisted registrations
 * from {@link ExporterRegistryService} and starts them via {@link ExportersManager}.
 */
@Component
public class ExporterAutoStarter implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ExporterAutoStarter.class);

    private final ExporterRegistryService registryService;
    private final Optional<ExportersManager> exportersManager;
    private final RegistrationLaunchFailureStore launchFailureStore;

    @Autowired
    public ExporterAutoStarter(ExporterRegistryService registryService,
                               Optional<ExportersManager> exportersManager,
                               RegistrationLaunchFailureStore launchFailureStore) {
        this.registryService = registryService;
        this.exportersManager = exportersManager;
        this.launchFailureStore = Objects.requireNonNull(launchFailureStore, "launchFailureStore must not be null");
    }

    public ExporterAutoStarter(ExporterRegistryService registryService,
                               Optional<ExportersManager> exportersManager) {
        this(registryService, exportersManager, new RegistrationLaunchFailureStore());
    }

    @Override
    public void run(ApplicationArguments args) {
        ExportersManager manager = exportersManager.orElse(null);
        if (manager == null) {
            log.debug("ExportersManager not available, skipping auto-start of registered exporters");
            return;
        }

        List<ExporterRegistrationDto> registrations = registryService.findAll();
        if (registrations.isEmpty()) {
            log.debug("No registered exporters to auto-start");
            return;
        }

        log.info("Auto-starting {} registered exporter(s)", registrations.size());

        applySuppressions(manager, registrations);

        for (ExporterRegistrationDto reg : registrations) {
            processRegistration(manager, reg);
        }
    }

    /**
     * Переносит подавленные ключи из <b>всех</b> регистраций в менеджер до того, как поднимется хоть
     * один экспортёр.
     *
     * <p>Отдельный проход, а не «подавить и сразу стартовать» внутри {@link #processRegistration}:
     * {@code addClstFolder} заводит watcher, обработчики состава которого поднимают инфобазы
     * асинхронно, и папка из регистрации A может покрывать путь, подавленный в регистрации B, идущей
     * по списку позже. С одним проходом такой ключ успел бы стартовать.
     */
    private void applySuppressions(ExportersManager manager, List<ExporterRegistrationDto> registrations) {
        int applied = 0;
        for (ExporterRegistrationDto reg : registrations) {
            List<String> keys = reg.getSuppressedKeys();
            if (keys == null) {
                continue;
            }
            for (String key : keys) {
                manager.suppressExporter(key);
                applied++;
            }
        }
        if (applied > 0) {
            log.info("Applied {} exporter suppression(s) from the registry before auto-start", applied);
        }
    }

    private void processRegistration(ExportersManager manager, ExporterRegistrationDto reg) {
        if (!Boolean.TRUE.equals(reg.getEnabled())) {
            log.debug("Skipping disabled exporter: {} ({})", reg.getId(),
                    reg.getName() != null ? reg.getName() : reg.getFolder());
            return;
        }
        if (reg.getStorageIds() == null || reg.getStorageIds().isEmpty()) {
            log.warn("Skipping exporter {} ({}): no storageIds configured. "
                    + "Update the exporter with a valid storage binding.",
                    reg.getId(), reg.getName() != null ? reg.getName() : reg.getFolder());
            updateStatusSafely(reg.getId(), STATUS_NO_STORAGE);
            return;
        }
        try {
            startRegistration(manager, reg);
        } catch (Exception e) {
            log.warn("Failed to auto-start exporter {}", reg.getId(), e);
            launchFailureStore.recordFailure(reg.getId(), displayTarget(reg), reg.getStorageIds(), e);
            updateStatusSafely(reg.getId(), STATUS_ERROR);
        }
    }

    private void startRegistration(ExportersManager manager, ExporterRegistrationDto reg) {
        if (TYPE_FOLDER.equals(reg.getType())) {
            startFolderExporter(manager, reg);
        } else if (TYPE_DIRECT.equals(reg.getType())) {
            boolean started = manager.addDirectExporter(reg.getPath(), reg.getName(), reg.getStorageIds());
            launchFailureStore.clearFailure(reg.getId());
            updateStatusSafely(reg.getId(), started ? STATUS_RUNNING : STATUS_REGISTERED);
            log.info("Auto-started direct exporter '{}': started={}", reg.getName(), started);
        }
    }

    private void startFolderExporter(ExportersManager manager, ExporterRegistrationDto reg) {
        int started;
        try {
            ClstFolder clstFolder = new ClstFolder();
            clstFolder.setFolder(reg.getFolder());
            String mask = reg.getMask() != null ? reg.getMask() : ".*";
            String template = reg.getTemplate() != null ? reg.getTemplate() : "[IBNAME]";
            clstFolder.setTemplates(List.of(new TemplateItem(mask, template)));

            started = manager.addClstFolder(clstFolder, reg.getStorageIds(), reg.getId());
        } catch (Exception e) {
            launchFailureStore.recordFailure(reg.getId(), displayTarget(reg), reg.getStorageIds(), e);
            updateStatusSafely(reg.getId(), STATUS_ERROR);
            log.warn("Failed to auto-start folder exporter '{}'", reg.getFolder(), e);
            return;
        }
        launchFailureStore.clearFailure(reg.getId());
        updateStatusSafely(reg.getId(), STATUS_RUNNING);
        log.info("Auto-started folder exporter '{}' with {} storage(s): {} info base(s) discovered",
                reg.getFolder(), reg.getStorageIds().size(), started);
    }

    private void updateStatusSafely(String id, String status) {
        try {
            registryService.updateStatus(id, status);
        } catch (RuntimeException e) {
            log.warn("Failed to persist status {} for registration {}: {}", status, id, e.getMessage());
        }
    }

    private static String displayTarget(ExporterRegistrationDto reg) {
        if (TYPE_FOLDER.equals(reg.getType())) {
            return reg.getFolder();
        }
        return reg.getName() != null ? reg.getName() : reg.getPath();
    }
}
