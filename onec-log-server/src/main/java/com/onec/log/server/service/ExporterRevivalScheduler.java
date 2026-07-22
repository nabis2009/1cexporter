package com.onec.log.server.service;

import com.onec.log.manager.ExporterKey;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.starter.OnecLogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Periodically checks for dead exporters and restarts them.
 *
 * <p>Exporters may exit their lifecycle loop due to transient errors
 * ({@code ConfigurationException}, {@code InterruptedException}).
 * Once exited, they are removed from {@code runExporters} and never restarted
 * without external intervention. This scheduler provides that intervention.
 */
@Component
public class ExporterRevivalScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExporterRevivalScheduler.class);

    private final ExporterRegistryService registryService;
    private final Optional<ExportersManager> exportersManager;
    private final OnecLogProperties properties;

    ExporterRevivalScheduler(ExporterRegistryService registryService,
                             Optional<ExportersManager> exportersManager,
                             OnecLogProperties properties) {
        this.registryService = registryService;
        this.exportersManager = exportersManager;
        this.properties = properties;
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

        Set<String> disabledTags = registrations.stream()
                .filter(reg -> !Boolean.TRUE.equals(reg.getEnabled()))
                .map(ExporterRegistrationDto::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        int revivedFromWatchers = manager.reviveExporters(disabledTags);

        int revivedDirect = reviveDirectExporters(manager, registrations);

        int total = revivedFromWatchers + revivedDirect;
        if (total > 0) {
            log.info("Exporter revival: {} restarted (watchers: {}, direct: {})",
                    total, revivedFromWatchers, revivedDirect);
        } else {
            log.debug("Exporter revival: all exporters healthy");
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
                registryService.updateStatus(reg.getId(), "RUNNING");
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

    /** A direct, enabled registration with a path and at least one storage id is eligible for revival. */
    private boolean isRevivableDirect(ExporterRegistrationDto reg) {
        return "direct".equals(reg.getType())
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
