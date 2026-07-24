package com.onec.log.server.service;

import com.onec.log.server.dto.StorageDto;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class StorageServicePersistenceTest {

    @TempDir
    Path tempDir;

    private OnecLogProperties properties;
    private ExporterRegistryService exporterRegistryService;

    @BeforeEach
    void setUp() {
        properties = new OnecLogProperties();
        properties.getServer().setStoragesFile(tempDir.resolve("storages.json").toString());
        properties.getServer().setExportersFile(tempDir.resolve("exporters.json").toString());
        exporterRegistryService = new ExporterRegistryService(properties);
    }

    @Test
    void save_shouldPersistAndSurviveRestart() {
        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        service.save(StorageDto.builder()
                .type("clickhouse")
                .name("test-db")
                .url("jdbc:clickhouse://localhost:8123/default")
                .username("admin")
                .password("secret123")
                .apiKey("key:value")
                .build());

        var reloaded = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        var all = reloaded.findAll();

        assertEquals(1, all.size());
        StorageDto dto = all.getFirst();
        assertEquals("test-db", dto.getName());
        assertEquals("clickhouse", dto.getType());
        assertEquals("admin", dto.getUsername());
        assertNull(dto.getPassword(), "password must be sanitized in findAll response");
        assertNull(dto.getApiKey(), "apiKey must be sanitized in findAll response");

        // Verify sensitive data survives persistence via testConnection (uses internal storage)
        StorageDto testResult = reloaded.testConnection(dto.getId());
        assertEquals("ERROR", testResult.getStatus(), "connection should fail but proves data was loaded");
    }

    @Test
    void delete_shouldPersistRemoval() {
        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        StorageDto saved = service.save(StorageDto.builder()
                .type("elasticsearch")
                .name("es-node")
                .url("http://localhost:9200")
                .build());

        service.delete(saved.getId());

        var reloaded = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        assertTrue(reloaded.findAll().isEmpty());
    }

    @Test
    void loadFromFile_withMissingFile_startsEmpty() {
        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        assertTrue(service.findAll().isEmpty());
    }

    @Test
    void save_noTempFileRemains() throws IOException {
        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        service.save(StorageDto.builder()
                .type("loki")
                .name("loki-node")
                .url("http://localhost:3100")
                .build());

        try (var files = Files.list(tempDir)) {
            assertTrue(files.noneMatch(p -> p.toString().endsWith(".tmp")));
        }
    }

    @Test
    void save_whenPersistFails_throwsAndRollsBackInMemory() throws IOException {
        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        blockStoragesFileWithDirectory();

        StorageDto dto = StorageDto.builder()
                .type("clickhouse").name("db").url("jdbc:clickhouse://localhost:8123/default").build();

        assertThrows(PersistenceException.class, () -> service.save(dto));
        assertTrue(service.findAll().isEmpty(), "a failed save must not leave the storage in memory");
    }

    @Test
    void delete_whenPersistFails_throwsAndKeepsEntry() throws IOException {
        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        StorageDto saved = service.save(StorageDto.builder()
                .type("elasticsearch").name("es").url("http://localhost:9200").build());

        blockStoragesFileWithDirectory();

        assertThrows(PersistenceException.class, () -> service.delete(saved.getId()));
        assertEquals(1, service.findAll().size(), "a failed delete must keep the entry in memory");
    }

    /** Replaces the storages file with a non-empty directory so the atomic move fails (cross-platform). */
    private void blockStoragesFileWithDirectory() throws IOException {
        Path storagesFile = tempDir.resolve("storages.json");
        Files.deleteIfExists(storagesFile);
        Files.createDirectory(storagesFile);
        Files.writeString(storagesFile.resolve("blocker"), "x");
    }
}
