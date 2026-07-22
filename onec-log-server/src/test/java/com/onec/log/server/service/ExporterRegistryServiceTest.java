package com.onec.log.server.service;

import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class ExporterRegistryServiceTest {

    @TempDir
    Path tempDir;

    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        properties = new OnecLogProperties();
        properties.getServer().setExportersFile(tempDir.resolve("exporters.json").toString());
    }

    @Test
    void save_shouldPersistAndSurviveRestart() {
        var service = new ExporterRegistryService(properties);
        service.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/1cv8/reg_1541")
                .mask(".*")
                .template("[IBNAME]")
                .createdAt(Instant.now())
                .build());

        var reloaded = new ExporterRegistryService(properties);
        var all = reloaded.findAll();

        assertEquals(1, all.size());
        ExporterRegistrationDto dto = all.getFirst();
        assertEquals("folder", dto.getType());
        assertEquals("/opt/1cv8/reg_1541", dto.getFolder());
        assertEquals(".*", dto.getMask());
        assertEquals("[IBNAME]", dto.getTemplate());
        assertNotNull(dto.getId());
        assertNotNull(dto.getCreatedAt());
    }

    @Test
    void save_directExporter_shouldPersist() {
        var service = new ExporterRegistryService(properties);
        service.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/1cv8/reg_1541/some-uuid")
                .name("MyDatabase")
                .createdAt(Instant.now())
                .build());

        var reloaded = new ExporterRegistryService(properties);
        var all = reloaded.findAll();

        assertEquals(1, all.size());
        ExporterRegistrationDto dto = all.getFirst();
        assertEquals("direct", dto.getType());
        assertEquals("/opt/1cv8/reg_1541/some-uuid", dto.getPath());
        assertEquals("MyDatabase", dto.getName());
    }

    @Test
    void findById_shouldReturnSavedExporter() {
        var service = new ExporterRegistryService(properties);
        ExporterRegistrationDto saved = service.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/path/to/ib")
                .name("TestDB")
                .build());

        var found = service.findById(saved.getId());
        assertTrue(found.isPresent());
        assertEquals("TestDB", found.get().getName());
    }

    @Test
    void findById_withUnknownId_shouldReturnEmpty() {
        var service = new ExporterRegistryService(properties);
        assertTrue(service.findById("unknown-id").isEmpty());
    }

    @Test
    void delete_shouldPersistRemoval() {
        var service = new ExporterRegistryService(properties);
        ExporterRegistrationDto saved = service.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster")
                .build());

        assertTrue(service.delete(saved.getId()));

        var reloaded = new ExporterRegistryService(properties);
        assertTrue(reloaded.findAll().isEmpty());
    }

    @Test
    void delete_withUnknownId_shouldReturnFalse() {
        var service = new ExporterRegistryService(properties);
        assertFalse(service.delete("unknown-id"));
    }

    @Test
    void updateStatus_shouldPersistNewStatus() {
        var service = new ExporterRegistryService(properties);
        ExporterRegistrationDto saved = service.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/path")
                .name("DB")
                .status("REGISTERED")
                .build());

        ExporterRegistrationDto updated = service.updateStatus(saved.getId(), "RUNNING");
        assertNotNull(updated);
        assertEquals("RUNNING", updated.getStatus());

        var reloaded = new ExporterRegistryService(properties);
        assertEquals("RUNNING", reloaded.findById(saved.getId()).orElseThrow().getStatus());
    }

    @Test
    void updateStatus_withUnknownId_shouldReturnNull() {
        var service = new ExporterRegistryService(properties);
        assertNull(service.updateStatus("unknown-id", "RUNNING"));
    }

    @Test
    void save_shouldUpdateExistingById() {
        var service = new ExporterRegistryService(properties);
        ExporterRegistrationDto saved = service.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/old/path")
                .name("OldName")
                .build());

        service.save(saved.toBuilder()
                .path("/new/path")
                .name("NewName")
                .build());

        assertEquals(1, service.findAll().size());
        ExporterRegistrationDto updated = service.findById(saved.getId()).orElseThrow();
        assertEquals("/new/path", updated.getPath());
        assertEquals("NewName", updated.getName());
    }

    @Test
    void loadFromFile_withMissingFile_startsEmpty() {
        var service = new ExporterRegistryService(properties);
        assertTrue(service.findAll().isEmpty());
    }

    @Test
    void save_noTempFileRemains() throws IOException {
        var service = new ExporterRegistryService(properties);
        service.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster")
                .build());

        try (var files = Files.list(tempDir)) {
            assertTrue(files.noneMatch(p -> p.toString().endsWith(".tmp")));
        }
    }

    @Test
    void save_generatesIdFromType() {
        var service = new ExporterRegistryService(properties);

        ExporterRegistrationDto folder = service.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder("/opt/cluster")
                .build());
        assertTrue(folder.getId().startsWith("folder-"));

        ExporterRegistrationDto direct = service.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/path")
                .name("DB")
                .build());
        assertTrue(direct.getId().startsWith("direct-"));
    }

    @Test
    void save_preservesExplicitId() {
        var service = new ExporterRegistryService(properties);
        ExporterRegistrationDto saved = service.save(ExporterRegistrationDto.builder()
                .id("my-custom-id")
                .type("direct")
                .path("/path")
                .name("DB")
                .build());
        assertEquals("my-custom-id", saved.getId());
    }
}
