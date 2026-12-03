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

    /**
     * Red without the {@code loadIncomplete} guard: a truncated file makes {@code readValue} throw, the
     * failure is logged and swallowed, the map stays empty — and the first {@code save} then writes a
     * one-element list over the file, destroying every storage that was in it. The test asserts on the
     * bytes on disk, not on the in-memory view, because the in-memory view is the thing that is wrong.
     */
    @Test
    void save_whenTheFileCouldNotBeRead_refusesInsteadOfTruncatingIt() throws IOException {
        Path file = Path.of(properties.getServer().getStoragesFile());
        var complete = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        complete.save(StorageDto.builder()
                .type("clickhouse").name("keep-me").url("jdbc:clickhouse://localhost:8123/default").build());
        complete.save(StorageDto.builder()
                .type("elasticsearch").name("keep-me-too").url("http://localhost:9200").build());

        // Truncate mid-array, the way an interrupted copy or a hand edit leaves it.
        String intact = Files.readString(file);
        Files.writeString(file, intact.substring(0, intact.length() / 2));
        String damaged = Files.readString(file);

        var afterDamage = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        assertTrue(afterDamage.findAll().isEmpty(), "неполное чтение не должно выдавать себя за полный список");

        PersistenceException refused = assertThrows(PersistenceException.class,
                () -> afterDamage.save(StorageDto.builder()
                        .type("loki").name("new-one").url("http://localhost:3100").build()),
                "запись поверх непрочитанного файла обязана отказывать, а не выполняться");
        assertTrue(refused.getMessage().contains(file.toAbsolutePath().toString()),
                "в сообщении должен быть путь к файлу: " + refused.getMessage());

        assertEquals(damaged, Files.readString(file),
                "файл обязан остаться нетронутым — иначе оба хранилища исчезли бы с диска");
    }

    /**
     * Red while the auto-migration write shared the load {@code catch}: a failure there raised
     * {@code loadIncomplete}, so every later save answered 503 and the operator was told to repair a
     * file that had been read correctly and was perfectly intact. Reading and writing need opposite
     * treatment — after a failed <em>write</em> the map is a complete picture of the file, so writing
     * it later is exactly what should happen.
     *
     * <p>The write is broken with a directory where the temp file goes: deterministic, and unlike
     * {@code chmod} it also works when the tests run as root.
     */
    @Test
    void failedSecretMigration_doesNotDisableSaving() throws IOException {
        Path file = Path.of(properties.getServer().getStoragesFile());
        // A plain-text secret is what triggers the migration write on load.
        Files.writeString(file, """
                [
                  {"id":"a","type":"loki","name":"legacy","url":"http://loki:3100","apiKey":"plain-secret"}
                ]
                """);
        Path tempPath = file.resolveSibling(file.getFileName() + ".tmp");
        Files.createDirectory(tempPath);

        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);

        assertEquals(1, service.findAll().size(), "чтение прошло полностью — список обязан быть на месте");

        // persistToFile's own finally already removed the blocker (deleteIfExists works on an empty
        // directory), so this is belt-and-braces rather than the thing that unblocks the save.
        Files.deleteIfExists(tempPath);
        assertDoesNotThrow(() -> service.save(StorageDto.builder()
                        .type("clickhouse").name("added-later").url("jdbc:clickhouse://h:8123/d").build()),
                "отказ миграции сломал запись, хотя файл прочитан целиком и не повреждён");

        var reloaded = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        assertEquals(2, reloaded.findAll().size(), "оба хранилища обязаны пережить перезапуск");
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

    /**
     * Red without the per-field guard in {@code StorageService.decryptOrKeep}: {@code decryptSecrets}
     * threw on the first unreadable secret, the load loop in {@code loadFromFile} aborted, and the
     * next {@code save} wrote the truncated map over the file — losing every storage that sat after
     * the bad one. Reachable whenever {@code .storages.key} is lost or replaced.
     */
    @Test
    void undecryptableSecretDoesNotDropOtherStorages() throws IOException {
        // The key file must exist — a missing key is a different, deliberately fatal scenario
        // (FieldEncryptor refuses to regenerate). Here the key is present but does not match the
        // stored ciphertext, which is what a restored-from-backup or rotated key looks like.
        new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        assertTrue(Files.exists(tempDir.resolve(".storages.key")));

        // Valid Base64 of 40 bytes: passes FieldEncryptor.isEncrypted, fails the GCM tag check.
        String unreadable = "{enc}" + java.util.Base64.getEncoder()
                .encodeToString(new byte[40]);
        Files.writeString(tempDir.resolve("storages.json"), """
                [
                  {"id":"a","type":"clickhouse","name":"broken","url":"jdbc:clickhouse://h:8123/d",
                   "password":"%s"},
                  {"id":"b","type":"loki","name":"healthy","url":"http://loki:3100"}
                ]
                """.formatted(unreadable));

        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);

        assertEquals(2, service.findAll().size(), "оба хранилища должны загрузиться");

        // Any mutation rewrites the whole file from the in-memory map.
        service.save(StorageDto.builder()
                .type("loki").name("third").url("http://loki2:3100").build());

        var reloaded = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        assertEquals(3, reloaded.findAll().size(), "сохранение не должно затирать соседние хранилища");
        assertTrue(Files.readString(tempDir.resolve("storages.json")).contains(unreadable),
                "нерасшифрованный секрет должен сохраниться как есть, чтобы его можно было вернуть с ключом");
    }

    /**
     * Red without moving {@code mergeSecrets} under the write lock: the two threads read the same
     * pre-change secret outside the lock, and the one whose incoming password is blank (the ordinary
     * UI edit — {@code sanitizeForResponse} strips secrets from responses) writes that stale value
     * back over the fresh one. Asserted on disk as well as in memory, because only the file decides
     * what survives a restart.
     */
    @org.junit.jupiter.api.RepeatedTest(20)
    void concurrentSaves_doNotRevertAPasswordChange() throws Exception {
        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        String id = service.save(StorageDto.builder()
                .type("clickhouse").name("db").url("jdbc:clickhouse://h:8123/d")
                .username("admin").password("original")
                .build()).getId();

        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.CountDownLatch(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            // Changes the password.
            pool.submit(() -> runGuarded(start, done, () -> service.save(StorageDto.builder()
                    .id(id).type("clickhouse").name("db").url("jdbc:clickhouse://h:8123/d")
                    .username("admin").password("rotated")
                    .build())));
            // Edits an unrelated field; secrets come back blank, as the UI sends them.
            pool.submit(() -> runGuarded(start, done, () -> service.save(StorageDto.builder()
                    .id(id).type("clickhouse").name("db").url("jdbc:clickhouse://h:8123/d")
                    .username("operator")
                    .build())));
            start.countDown();
            assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS), "потоки не уложились в таймаут");
        }

        // Read back through a fresh instance: the file stores the password encrypted, so asserting on
        // the raw JSON would pass no matter what. getStorageConfig is the only accessor that returns
        // the decrypted secret (findAll/findById sanitise it away).
        var reloaded = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        String password = reloaded.getStorageConfig(id).orElseThrow().password();
        assertEquals("rotated", password, "смена пароля не должна молча откатываться");
    }

    private static void runGuarded(java.util.concurrent.CountDownLatch start,
                                   java.util.concurrent.CountDownLatch done,
                                   Runnable action) {
        try {
            start.await();
            action.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException _) {
            // A losing save may legitimately fail; the assertion is about what ends up on disk.
        } finally {
            done.countDown();
        }
    }

    /**
     * Red while truststore validation runs on the incoming DTO: a UI edit sends {@code truststorePath}
     * filled and {@code truststorePassword} blank (sanitizeForResponse cleared it), so validation
     * opened the store with a null password and every subsequent save failed.
     *
     * <p>The format must be {@code .jks}: {@code SslUtils.loadTrustStore} ignores the password for
     * PEM/CRT/CER entirely (green without the fix) and leaves it null for PKCS12, where the outcome
     * depends on whether the container is encrypted. Only JKS substitutes {@code "changeit"} and
     * therefore fails deterministically on any other password.
     */
    @Test
    void resavingWithBlankTruststorePassword_usesTheStoredOne() throws Exception {
        Path truststore = tempDir.resolve("trust.jks");
        char[] password = "trustpass".toCharArray();
        java.security.KeyStore ks = java.security.KeyStore.getInstance("JKS");
        ks.load(null, password);
        try (var out = Files.newOutputStream(truststore)) {
            ks.store(out, password);
        }

        var service = new StorageService(properties, new StorageConnectionTester(10), exporterRegistryService);
        String id = service.save(StorageDto.builder()
                .type("elasticsearch").name("es").url("https://es:9200")
                .truststorePath(truststore.toString())
                .truststorePassword("trustpass")
                .build()).getId();

        // Exactly what the UI sends back: the path stays, the secret does not.
        StorageDto edited = StorageDto.builder()
                .id(id).type("elasticsearch").name("es-renamed").url("https://es:9200")
                .truststorePath(truststore.toString())
                .build();

        assertDoesNotThrow(() -> service.save(edited),
                "повторное сохранение не должно требовать повторного ввода пароля truststore");
        assertEquals("es-renamed", service.findById(id).orElseThrow().getName());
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
