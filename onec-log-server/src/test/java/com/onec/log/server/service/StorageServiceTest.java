package com.onec.log.server.service;

import com.onec.log.manager.DynamicStorageConfig;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageServiceTest {

    @TempDir
    Path tempDir;

    private StorageService storageService;

    private ExporterRegistryService exporterRegistryService;

    @BeforeEach
    void setUp() {
        var properties = new OnecLogProperties();
        properties.getServer().setStoragesFile(tempDir.resolve("storages.json").toString());
        properties.getServer().setExportersFile(tempDir.resolve("exporters.json").toString());
        var connectionTester = new StorageConnectionTester(10);
        exporterRegistryService = new ExporterRegistryService(properties);
        storageService = new StorageService(properties, connectionTester, exporterRegistryService);
    }

    @Test
    void findAll_emptyInitially() {
        assertTrue(storageService.findAll().isEmpty());
    }

    @Test
    void save_assignsIdWhenMissing() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("test-ch")
                .url("jdbc:clickhouse://localhost:8123/default")
                .build());

        assertNotNull(saved.getId());
        assertTrue(saved.getId().startsWith("clickhouse-"));
    }

    @Test
    void save_preservesExistingId() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .id("custom-id-123")
                .type("elasticsearch")
                .name("test-es")
                .url("http://localhost:9200")
                .build());

        assertEquals("custom-id-123", saved.getId());
    }

    @Test
    void save_setsStatusToUnknown() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("logstash")
                .name("test-ls")
                .url("http://localhost:5044")
                .build());

        assertEquals("UNKNOWN", saved.getStatus());
    }

    @Test
    void save_updatesExistingStorage() {
        StorageDto first = storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("original")
                .url("jdbc:clickhouse://localhost:8123/default")
                .build());

        StorageDto updated = storageService.save(StorageDto.builder()
                .id(first.getId())
                .type("clickhouse")
                .name("updated")
                .url("jdbc:clickhouse://localhost:8123/newdb")
                .build());

        assertEquals(first.getId(), updated.getId());
        assertEquals("updated", updated.getName());
        assertEquals(1, storageService.findAll().size());
    }

    @Test
    void findById_returnsStorageWhenExists() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("loki")
                .name("test-loki")
                .url("http://localhost:3100")
                .build());

        Optional<StorageDto> found = storageService.findById(saved.getId());
        assertTrue(found.isPresent());
        assertEquals("test-loki", found.get().getName());
    }

    @Test
    void findById_returnsEmptyWhenNotExists() {
        Optional<StorageDto> found = storageService.findById("nonexistent");
        assertTrue(found.isEmpty());
    }

    @Test
    void delete_removesExistingStorage() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("to-delete")
                .url("jdbc:clickhouse://localhost:8123/default")
                .build());

        boolean deleted = storageService.delete(saved.getId());

        assertTrue(deleted);
        assertTrue(storageService.findById(saved.getId()).isEmpty());
        assertTrue(storageService.findAll().isEmpty());
    }

    @Test
    void delete_returnsFalseWhenNotExists() {
        assertFalse(storageService.delete("nonexistent"));
    }

    @Test
    void findAll_returnsImmutableCopy() {
        storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("ch1")
                .url("jdbc:clickhouse://localhost:8123/default")
                .build());

        List<StorageDto> all = storageService.findAll();
        var emptyDto = StorageDto.builder().build();
        assertThrows(UnsupportedOperationException.class, () -> all.add(emptyDto));
    }

    @Test
    void testConnection_throwsForNonexistentStorage() {
        assertThrows(IllegalArgumentException.class,
                () -> storageService.testConnection("nonexistent"));
    }

    @Test
    void testConnection_returnsErrorForUnknownType() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("unknown_type")
                .name("test")
                .url("http://localhost:1234")
                .build());

        StorageDto result = storageService.testConnection(saved.getId());

        assertEquals("ERROR", result.getStatus());
        assertNotNull(result.getLastError());
        assertTrue(result.getLastError().contains("Unknown storage type"));
    }

    @Test
    void testConnection_returnsErrorForLokiType_whenServerUnavailable() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("loki")
                .name("test-loki")
                .url("http://localhost:3100")
                .build());

        StorageDto result = storageService.testConnection(saved.getId());

        assertEquals("ERROR", result.getStatus());
        assertNotNull(result.getLastError());
    }

    @Test
    void testConnection_returnsErrorForAlloyType_whenServerUnavailable() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("alloy")
                .name("test-alloy")
                .url("http://localhost:4318")
                .build());

        StorageDto result = storageService.testConnection(saved.getId());

        assertEquals("ERROR", result.getStatus());
    }

    @Test
    void testConnection_clickhouse_failsWithInvalidUrl() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("bad-ch")
                .url("not-a-jdbc-url")
                .build());

        StorageDto result = storageService.testConnection(saved.getId());

        assertEquals("ERROR", result.getStatus());
        assertNotNull(result.getLastError());
    }

    @Test
    void save_clickhouse_failsWithBlankUrl() {
        var dto = StorageDto.builder()
                .type("clickhouse")
                .name("blank-ch")
                .url("")
                .build();
        assertThrows(IllegalArgumentException.class, () -> storageService.save(dto));
    }

    @Test
    void save_logstash_failsWithBlankUrl() {
        var dto = StorageDto.builder()
                .type("logstash")
                .name("blank-ls")
                .url("")
                .build();
        assertThrows(IllegalArgumentException.class, () -> storageService.save(dto));
    }

    @Test
    void testConnection_logstash_failsWithInvalidUrl() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("logstash")
                .name("bad-ls")
                .url("not a valid url")
                .build());

        StorageDto result = storageService.testConnection(saved.getId());

        assertEquals("ERROR", result.getStatus());
    }

    @Test
    void save_multipleStorages_allRetrievable() {
        storageService.save(StorageDto.builder()
                .type("clickhouse").name("ch1").url("jdbc:clickhouse://host1:8123/db").build());
        storageService.save(StorageDto.builder()
                .type("elasticsearch").name("es1").url("http://host2:9200").build());
        storageService.save(StorageDto.builder()
                .type("loki").name("loki1").url("http://host3:3100").build());

        assertEquals(3, storageService.findAll().size());
    }

    @Test
    void constructor_withNullProperties_throwsNpe() {
        var tester = new StorageConnectionTester(10);
        var exception = assertThrows(NullPointerException.class,
                () -> new StorageService(null, tester, exporterRegistryService));
        assertEquals("properties must not be null", exception.getMessage());
    }

    @Test
    void constructor_withNullConnectionTester_throwsNpe() {
        var properties = new OnecLogProperties();
        properties.getServer().setStoragesFile(tempDir.resolve("storages.json").toString());
        var exception = assertThrows(NullPointerException.class,
                () -> new StorageService(properties, null, exporterRegistryService));
        assertEquals("connectionTester must not be null", exception.getMessage());
    }

    @Test
    void getActiveStorageConfig_emptyWhenNoStorages() {
        Optional<DynamicStorageConfig> config = storageService.getActiveStorageConfig();
        assertTrue(config.isEmpty());
    }

    @Test
    void getActiveStorageConfig_returnsFirstStorageConfig() {
        storageService.save(StorageDto.builder()
                .type("loki")
                .name("test-loki")
                .url("http://localhost:3100")
                .username("user1")
                .password("secret")
                .bearerToken("token123")
                .tenantId("tenant-1")
                .gzipEnabled(true)
                .separation("H")
                .build());

        Optional<DynamicStorageConfig> config = storageService.getActiveStorageConfig();
        assertTrue(config.isPresent());

        DynamicStorageConfig c = config.get();
        assertEquals("loki", c.type());
        assertEquals("http://localhost:3100", c.url());
        assertEquals("user1", c.username());
        assertEquals("secret", c.password());
        assertEquals("token123", c.bearerToken());
        assertEquals("tenant-1", c.tenantId());
        assertTrue(c.gzipEnabled());
        assertEquals("H", c.separation());
    }

    @Test
    void getActiveStorageConfig_includesFileStorageFields() {
        storageService.save(StorageDto.builder()
                .type("file")
                .name("test-file")
                .outputDirectory("/tmp/export")
                .fileFormat("json")
                .maxFileSizeMb(200L)
                .rotationEnabled(true)
                .build());

        Optional<DynamicStorageConfig> config = storageService.getActiveStorageConfig();
        assertTrue(config.isPresent());

        DynamicStorageConfig c = config.get();
        assertEquals("file", c.type());
        assertEquals("/tmp/export", c.outputDirectory());
        assertEquals("json", c.fileFormat());
        assertEquals(200L, c.maxFileSizeMb());
        assertTrue(c.rotationEnabled());
    }

    @Test
    void getActiveStorageConfig_passwordNotSanitized() {
        storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("test-ch")
                .url("jdbc:clickhouse://localhost:8123/default")
                .password("my-secret-password")
                .build());

        Optional<DynamicStorageConfig> config = storageService.getActiveStorageConfig();
        assertTrue(config.isPresent());
        assertEquals("my-secret-password", config.get().password());
    }

    @Test
    void getStorageConfig_returnsConfigById() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("loki")
                .name("loki-by-id")
                .url("http://localhost:3100")
                .build());

        Optional<DynamicStorageConfig> config = storageService.getStorageConfig(saved.getId());
        assertTrue(config.isPresent());
        assertEquals("loki", config.get().type());
        assertEquals("http://localhost:3100", config.get().url());
    }

    @Test
    void getStorageConfig_returnsEmptyForNonexistentId() {
        Optional<DynamicStorageConfig> config = storageService.getStorageConfig("nonexistent-id");
        assertTrue(config.isEmpty());
    }

    @Test
    void save_rejectsDuplicateName() {
        storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("MyStorage")
                .url("jdbc:clickhouse://host1:8123/db")
                .build());

        var duplicateDto = StorageDto.builder()
                .type("elasticsearch")
                .name("mystorage")
                .url("http://host2:9200")
                .build();
        assertThrows(IllegalArgumentException.class, () -> storageService.save(duplicateDto));
    }

    @Test
    void save_allowsSameNameForSameId() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("MyStorage")
                .url("jdbc:clickhouse://host1:8123/db")
                .build());

        // Updating the same entry with the same name should work
        StorageDto updated = storageService.save(StorageDto.builder()
                .id(saved.getId())
                .type("clickhouse")
                .name("MyStorage")
                .url("jdbc:clickhouse://host1:8123/newdb")
                .build());

        assertEquals(saved.getId(), updated.getId());
    }

    @Test
    void delete_failsWhenExportersBound() {
        StorageDto saved = storageService.save(StorageDto.builder()
                .type("clickhouse")
                .name("bound-storage")
                .url("jdbc:clickhouse://localhost:8123/default")
                .build());

        // Register an exporter bound to this storage
        exporterRegistryService.save(ExporterRegistrationDto.builder()
                .type("direct")
                .path("/opt/path")
                .name("TestDB")
                .storageIds(java.util.List.of(saved.getId()))
                .build());

        String storageId = saved.getId();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> storageService.delete(storageId));
        assertTrue(ex.getMessage().contains("1 exporter(s) are bound to it"));
    }

    @Test
    void save_publishesStorageSavedEventAfterPersisting() {
        var published = new java.util.ArrayList<Object>();
        OnecLogProperties props = new OnecLogProperties();
        props.getServer().setStoragesFile(tempDir.resolve("storages-events.json").toString());
        var serviceWithPublisher = new StorageService(
                props, new StorageConnectionTester(10), exporterRegistryService, published::add);

        StorageDto saved = serviceWithPublisher.save(StorageDto.builder()
                .id("s-evt")
                .type("clickhouse")
                .name("EventCH")
                .url("jdbc:clickhouse://localhost:8123/default")
                .build());

        assertEquals(1, published.size());
        assertEquals(new StorageSavedEvent(saved.getId()), published.getFirst());
    }
}
