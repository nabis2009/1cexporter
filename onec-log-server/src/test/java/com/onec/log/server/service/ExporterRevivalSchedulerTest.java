package com.onec.log.server.service;

import com.onec.log.manager.ExporterKey;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExporterRevivalSchedulerTest {

    @TempDir
    Path tempDir;

    private ExporterRegistryService registryService;
    private ExportersManager manager;
    private ExporterRevivalScheduler scheduler;

    @BeforeEach
    void setUp() {
        var properties = new OnecLogProperties();
        properties.getServer().setExportersFile(tempDir.resolve("exporters.json").toString());
        registryService = new ExporterRegistryService(properties);
        manager = mock(ExportersManager.class);
        when(manager.isRunning()).thenReturn(true);
        scheduler = new ExporterRevivalScheduler(registryService, Optional.of(manager), properties);
    }

    @Test
    void reviveDeadExporters_passesDisabledTagsToReviveExporters() {
        ExporterRegistrationDto disabled = registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster")
                .storageIds(List.of("s1"))
                .enabled(false)
                .build());

        registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster2")
                .storageIds(List.of("s1"))
                .enabled(true)
                .build());

        when(manager.getActiveExporters()).thenReturn(Set.of());

        scheduler.reviveDeadExporters();

        verify(manager).reviveExporters(Set.of(disabled.getId()));
    }

    @Test
    void reviveDeadExporters_enabledFolder_notExcluded() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster")
                .storageIds(List.of("s1"))
                .enabled(true)
                .build());

        when(manager.getActiveExporters()).thenReturn(Set.of());

        scheduler.reviveDeadExporters();

        verify(manager).reviveExporters(Set.of());
    }

    @Test
    void reviveDeadExporters_disabledDirect_notRevived() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/1cv8/ib1")
                .name("DB1")
                .storageIds(List.of("s1"))
                .enabled(false)
                .build());

        when(manager.getActiveExporters()).thenReturn(Set.of());

        scheduler.reviveDeadExporters();

        verify(manager, never()).addDirectExporter(anyString(), anyString(), anyList());
    }

    @Test
    void reviveDeadExporters_enabledDirect_notActive_revived() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/1cv8/ib1")
                .name("DB1")
                .storageIds(List.of("s1"))
                .enabled(true)
                .build());

        when(manager.getActiveExporters()).thenReturn(Set.of());
        when(manager.addDirectExporter("/opt/1cv8/ib1", "DB1", List.of("s1"))).thenReturn(true);

        scheduler.reviveDeadExporters();

        verify(manager).addDirectExporter("/opt/1cv8/ib1", "DB1", List.of("s1"));
    }

    @Test
    void reviveDeadExporters_enabledDirect_alreadyActive_skipped() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/1cv8/ib1")
                .name("DB1")
                .storageIds(List.of("s1"))
                .enabled(true)
                .build());

        String compositeKey = new ExporterKey("/opt/1cv8/ib1", "s1").toKey();
        when(manager.getActiveExporters()).thenReturn(Set.of(compositeKey));

        scheduler.reviveDeadExporters();

        verify(manager, never()).addDirectExporter(anyString(), anyString(), anyList());
    }

    @Test
    void reviveDeadExporters_multipleDisabled_allTagsExcluded() {
        ExporterRegistrationDto disabled1 = registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster1")
                .storageIds(List.of("s1"))
                .enabled(false)
                .build());

        ExporterRegistrationDto disabled2 = registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster1")
                .mask("DB2.*")
                .storageIds(List.of("s1"))
                .enabled(false)
                .build());

        when(manager.getActiveExporters()).thenReturn(Set.of());

        scheduler.reviveDeadExporters();

        verify(manager).reviveExporters(Set.of(disabled1.getId(), disabled2.getId()));
    }

    @Test
    void reviveDeadExporters_managerNotRunning_noAction() {
        when(manager.isRunning()).thenReturn(false);

        scheduler.reviveDeadExporters();

        verify(manager, never()).reviveExporters();
        verify(manager, never()).reviveExporters(any());
    }

    @Test
    void reviveDeadExporters_revivalDisabled_noAction() {
        var properties = new OnecLogProperties();
        properties.getServer().setExportersFile(tempDir.resolve("exporters2.json").toString());
        properties.getServer().setExporterRevivalIntervalMs(0);
        var disabledScheduler = new ExporterRevivalScheduler(
                registryService, Optional.of(manager), properties);

        disabledScheduler.reviveDeadExporters();

        verify(manager, never()).reviveExporters();
    }
}
