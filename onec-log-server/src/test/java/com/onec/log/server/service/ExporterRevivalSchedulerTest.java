package com.onec.log.server.service;

import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.manager.ClstFolder;
import com.onec.log.manager.ExporterKey;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExporterRevivalSchedulerTest {

    @TempDir
    Path tempDir;

    private ExporterRegistryService registryService;
    private ExportersManager manager;
    private RegistrationLaunchFailureStore launchFailureStore;
    private ExporterRevivalScheduler scheduler;

    @BeforeEach
    void setUp() {
        var properties = new OnecLogProperties();
        properties.getServer().setExportersFile(tempDir.resolve("exporters.json").toString());
        registryService = new ExporterRegistryService(properties);
        manager = mock(ExportersManager.class);
        when(manager.isRunning()).thenReturn(true);
        launchFailureStore = new RegistrationLaunchFailureStore();
        scheduler = new ExporterRevivalScheduler(
                registryService, Optional.of(manager), properties, launchFailureStore);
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

    @Test
    void reviveDeadExporters_directExporter_doesNotRewriteExportersFile() throws Exception {
        ExporterRegistrationDto reg = registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/1cv8/ib1")
                .name("DB1")
                .storageIds(List.of("s1"))
                .enabled(true)
                .status("ERROR")
                .build());

        Path exportersFile = tempDir.resolve("exporters.json");
        FileTime epoch = FileTime.from(Instant.EPOCH);
        Files.setLastModifiedTime(exportersFile, epoch);

        when(manager.getActiveExporters()).thenReturn(Set.of());
        when(manager.addDirectExporter("/opt/1cv8/ib1", "DB1", List.of("s1"))).thenReturn(true);

        scheduler.reviveDeadExporters();

        verify(manager).addDirectExporter("/opt/1cv8/ib1", "DB1", List.of("s1"));
        assertThat(Files.getLastModifiedTime(exportersFile))
                .as("ревайвал прямого экспортёра не должен переписывать exporters.json (#96)")
                .isEqualTo(epoch);
        assertThat(registryService.findById(reg.getId()).orElseThrow().getStatus()).isEqualTo("ERROR");
    }

    @Test
    void reviveDeadExporters_missingFolderWatcher_recordsFailureThenRevivesOnceFolderAppears() {
        ExporterRegistrationDto folderReg = registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/mnt/late-cluster")
                .mask(".*")
                .template("[IBNAME]")
                .storageIds(List.of("s1"))
                .enabled(true)
                .status("ERROR")
                .build());

        when(manager.getActiveExporters()).thenReturn(Set.of());
        when(manager.hasClstFolder(folderReg.getId())).thenReturn(false);
        when(manager.addClstFolder(any(ClstFolder.class), eq(List.of("s1")), eq(folderReg.getId())))
                .thenThrow(new ConfigurationException("Cluster folder does not exist: /mnt/late-cluster"))
                .thenReturn(2);

        // Тик 1: каталог ещё не смонтирован — причина записана в память.
        scheduler.reviveDeadExporters();
        assertThat(launchFailureStore.findById(folderReg.getId()))
                .isPresent()
                .get()
                .satisfies(failure -> {
                    assertThat(failure.target()).isEqualTo("/mnt/late-cluster");
                    assertThat(failure.maskedReason()).contains("Cluster folder does not exist");
                    assertThat(failure.attempts()).isEqualTo(1);
                });

        // Тик 2: каталог появился — watcher создан, отказ снят, статус обновлён.
        scheduler.reviveDeadExporters();
        assertThat(launchFailureStore.findById(folderReg.getId())).isEmpty();
        assertThat(registryService.findById(folderReg.getId()).orElseThrow().getStatus())
                .isEqualTo("RUNNING");

        // Тик 3: watcher уже есть — повторно не пересоздаётся.
        when(manager.hasClstFolder(folderReg.getId())).thenReturn(true);
        scheduler.reviveDeadExporters();
        verify(manager, times(2))
                .addClstFolder(any(ClstFolder.class), eq(List.of("s1")), eq(folderReg.getId()));
    }

    @Test
    void reviveDeadExporters_disabledFolderWithoutWatcher_isNotRevived() {
        ExporterRegistrationDto disabled = registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/mnt/disabled-cluster")
                .storageIds(List.of("s1"))
                .enabled(false)
                .build());

        when(manager.getActiveExporters()).thenReturn(Set.of());
        when(manager.hasClstFolder(disabled.getId())).thenReturn(false);

        scheduler.reviveDeadExporters();

        verify(manager, never()).addClstFolder(any(ClstFolder.class), anyList(), anyString());
    }

    @Test
    void reviveDeadExporters_prunesOrphanedOrDisabledLaunchFailures() {
        ExporterRegistrationDto disabled = registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/mnt/disabled")
                .storageIds(List.of("s1"))
                .enabled(false)
                .build());
        launchFailureStore.recordFailure(disabled.getId(), "/mnt/disabled", List.of("s1"),
                new ConfigurationException("missing"));
        launchFailureStore.recordFailure("deleted-reg", "/mnt/deleted", List.of("s1"),
                new ConfigurationException("missing"));

        when(manager.getActiveExporters()).thenReturn(Set.of());

        scheduler.reviveDeadExporters();

        assertThat(launchFailureStore.findAll()).isEmpty();
    }

    @Test
    void onStorageSaved_bringsRetryForwardForThatStorageAndRevivesExitedExporters() {
        ExporterRegistrationDto disabledFolder = registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/mnt/disabled")
                .storageIds(List.of("s1"))
                .enabled(false)
                .build());
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/1cv8/ib1")
                .name("DB1")
                .storageIds(List.of("s1"))
                .enabled(true)
                .build());

        when(manager.getActiveExporters()).thenReturn(Set.of());
        when(manager.addDirectExporter("/opt/1cv8/ib1", "DB1", List.of("s1"))).thenReturn(true);

        scheduler.onStorageSaved(new StorageSavedEvent("s1"));

        var order = org.mockito.Mockito.inOrder(manager);
        order.verify(manager).bringRetryForwardForStorage("s1");
        order.verify(manager).reviveExporters(Set.of(disabledFolder.getId()));
        order.verify(manager).addDirectExporter("/opt/1cv8/ib1", "DB1", List.of("s1"));
    }

    @Test
    void onConfigSaved_revivesExitedExportersOnlyWhenExportEnabled() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/1cv8/ib1")
                .name("DB1")
                .storageIds(List.of("s1"))
                .enabled(true)
                .build());
        when(manager.getActiveExporters()).thenReturn(Set.of());

        scheduler.onConfigSaved(new ConfigSavedEvent(false));
        verify(manager, never()).reviveExporters(any());
        verify(manager, never()).addDirectExporter(anyString(), anyString(), anyList());

        scheduler.onConfigSaved(new ConfigSavedEvent(true));
        verify(manager).reviveExporters(Set.of());
        verify(manager).addDirectExporter("/opt/1cv8/ib1", "DB1", List.of("s1"));
    }
}
