package com.onec.log.server.service;

import com.onec.log.manager.ClstFolder;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExporterAutoStarterTest {

    @TempDir
    Path tempDir;

    private ExporterRegistryService registryService;
    private ExportersManager exportersManager;
    private ExporterAutoStarter autoStarter;

    @BeforeEach
    void setUp() {
        var properties = new OnecLogProperties();
        properties.getServer().setExportersFile(tempDir.resolve("exporters.json").toString());
        registryService = new ExporterRegistryService(properties);
        exportersManager = mock(ExportersManager.class);
        autoStarter = new ExporterAutoStarter(registryService, Optional.of(exportersManager));
    }

    @Test
    void run_withNoRegistrations_shouldNotCallManager() {
        autoStarter.run(null);
        verifyNoInteractions(exportersManager);
    }

    @Test
    void run_shouldStartFolderExporter() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster")
                .mask("test.*")
                .template("[IBNAME]")
                .storageIds(List.of("storage-1"))
                .build());
        when(exportersManager.addClstFolder(any(ClstFolder.class), anyList(), anyString())).thenReturn(2);

        autoStarter.run(null);

        ArgumentCaptor<ClstFolder> folderCaptor = ArgumentCaptor.forClass(ClstFolder.class);
        ArgumentCaptor<String> tagCaptor = ArgumentCaptor.forClass(String.class);
        verify(exportersManager).addClstFolder(folderCaptor.capture(), eq(List.of("storage-1")), tagCaptor.capture());
        assertEquals("/opt/cluster", folderCaptor.getValue().getFolder());
        assertNotNull(tagCaptor.getValue(), "tag (registration ID) must not be null");
    }

    @Test
    void run_shouldStartDirectExporter() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/1cv8/ib-uuid")
                .name("TestDB")
                .storageIds(List.of("storage-2"))
                .build());
        when(exportersManager.addDirectExporter(anyString(), anyString(), anyList())).thenReturn(true);

        autoStarter.run(null);

        verify(exportersManager).addDirectExporter("/opt/1cv8/ib-uuid", "TestDB", List.of("storage-2"));
    }

    @Test
    void run_appliesEverySuppressionBeforeStartingAnyExporter() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/ib-a")
                .name("A")
                .storageIds(List.of("storage-1"))
                .suppressedKeys(List.of("/opt/ib-a|storage-1"))
                .build());
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/ib-b")
                .name("B")
                .storageIds(List.of("storage-2"))
                .suppressedKeys(List.of("/opt/ib-b|storage-2"))
                .build());

        autoStarter.run(null);

        // Реализация «по регистрации: подавить, потом стартовать» даёт suppress, start, suppress,
        // start — и второй старт оказывается между подавлениями. Проверка идёт обобщёнными
        // матчерами именно потому, что порядок обхода регистраций не определён: findAll читает
        // ConcurrentHashMap. Значение имеет только то, что оба подавления легли до обоих стартов.
        InOrder inOrder = inOrder(exportersManager);
        inOrder.verify(exportersManager, times(2)).suppressExporter(anyString());
        inOrder.verify(exportersManager, times(2)).addDirectExporter(anyString(), anyString(), anyList());
    }

    @Test
    void run_appliesSuppressionOfKeyCoveredByAnotherRegistrationsFolder() {
        registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster")
                .storageIds(List.of("storage-1"))
                .build());
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/cluster/ib1")
                .name("IB1")
                .storageIds(List.of("storage-2"))
                .suppressedKeys(List.of("/opt/cluster/ib1|storage-2"))
                .build());

        autoStarter.run(null);

        verify(exportersManager).suppressExporter("/opt/cluster/ib1|storage-2");
    }

    @Test
    void run_withNoManager_shouldNotFail() {
        var starterWithoutManager = new ExporterAutoStarter(registryService, Optional.empty());
        registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/path")
                .name("DB")
                .storageIds(List.of("storage-1"))
                .build());

        assertDoesNotThrow(() -> starterWithoutManager.run(null));
    }

    @Test
    void run_withFailedExporter_shouldUpdateStatusToError() {
        ExporterRegistrationDto saved = registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/invalid")
                .name("BadDB")
                .storageIds(List.of("storage-1"))
                .build());
        when(exportersManager.addDirectExporter(anyString(), anyString(), anyList()))
                .thenThrow(new RuntimeException("Connection refused"));

        autoStarter.run(null);

        ExporterRegistrationDto updated = registryService.findById(saved.getId()).orElseThrow();
        assertEquals("ERROR", updated.getStatus());
    }

    @Test
    void run_withNullStorageIds_shouldSkipAndSetNoStorageStatus() {
        ExporterRegistrationDto saved = registryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/path")
                .name("OldDB")
                .build());

        autoStarter.run(null);

        verifyNoInteractions(exportersManager);
        ExporterRegistrationDto updated = registryService.findById(saved.getId()).orElseThrow();
        assertEquals("NO_STORAGE", updated.getStatus());
    }

    @Test
    void run_withFailedFolderRegistration_recordsLaunchFailure() {
        var launchFailureStore = new RegistrationLaunchFailureStore();
        var starter = new ExporterAutoStarter(
                registryService, Optional.of(exportersManager), launchFailureStore);
        ExporterRegistrationDto saved = registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/mnt/unmounted")
                .storageIds(List.of("storage-1"))
                .build());
        when(exportersManager.addClstFolder(any(ClstFolder.class), anyList(), anyString()))
                .thenThrow(new com.onec.log.core.exception.ConfigurationException(
                        "Cluster folder does not exist: /mnt/unmounted"));

        starter.run(null);

        var failure = launchFailureStore.findById(saved.getId()).orElseThrow();
        assertEquals("/mnt/unmounted", failure.target());
        assertEquals("ConfigurationException: Cluster folder does not exist: /mnt/unmounted",
                failure.maskedReason());
    }
}
