package com.onec.log.server.security;

import com.onec.log.server.config.SecurityProperties;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UserCredentialsStoreTest {

    @TempDir
    Path tempDir;

    private Path usersFile;
    private UserCredentialsStore store;
    private PasswordEncoder passwordEncoder;
    private JsonMapper objectMapper;

    @BeforeEach
    void setUp() {
        usersFile = tempDir.resolve("users.json");
        passwordEncoder = mock(PasswordEncoder.class);
        when(passwordEncoder.encode(anyString())).thenAnswer(inv -> "encoded:" + inv.getArgument(0));
        objectMapper = new JsonMapper();
        store = createStore(usersFile.toString());
    }

    @Test
    void loadAll_returnsAllUsers() {
        store.saveAll(List.of(
                new UserCredentials("alice", "pass1", UserRole.ADMIN, true),
                new UserCredentials("bob", "pass2", UserRole.USER, true)
        ));

        List<UserCredentials> users = store.loadAll();

        assertEquals(2, users.size());
    }

    @Test
    void findByUsername_found() {
        store.saveAll(List.of(
                new UserCredentials("alice", "pass1", UserRole.ADMIN, true),
                new UserCredentials("bob", "pass2", UserRole.USER, true)
        ));

        var result = store.findByUsername("bob");

        assertTrue(result.isPresent());
        assertEquals("bob", result.get().username());
    }

    @Test
    void findByUsername_notFound() {
        var result = store.findByUsername("nonexistent");

        assertTrue(result.isEmpty());
    }

    @Test
    void addUser_success() {
        store.addUser(new UserCredentials("newuser", "pass", UserRole.USER, true));

        var users = store.loadAll();
        assertEquals(2, users.size());
        assertTrue(users.stream().anyMatch(u -> u.username().equals("newuser")));
    }

    @Test
    void addUser_duplicateUsername_throws() {
        store.addUser(new UserCredentials("duplicate", "pass", UserRole.USER, true));

        var duplicate = new UserCredentials("duplicate", "pass2", UserRole.USER, true);
        assertThrows(IllegalArgumentException.class, () -> store.addUser(duplicate));
    }

    @Test
    void removeUser_success() {
        store.saveAll(List.of(
                new UserCredentials("admin", "pass", UserRole.ADMIN, true),
                new UserCredentials("toremove", "pass", UserRole.USER, true)
        ));

        store.removeUser("toremove");

        assertEquals(1, store.loadAll().size());
        assertTrue(store.findByUsername("toremove").isEmpty());
    }

    @Test
    void removeUser_notFound_throws() {
        assertThrows(IllegalArgumentException.class, () -> store.removeUser("ghost"));
    }

    @Test
    void updateUser_success() {
        store.saveAll(List.of(
                new UserCredentials("admin", "oldpass", UserRole.ADMIN, true)
        ));

        store.updateUser("admin", current ->
                new UserCredentials(current.username(), "newpass", current.role(), current.enabled()));

        var updated = store.findByUsername("admin");
        assertTrue(updated.isPresent());
        assertEquals("newpass", updated.get().password());
    }

    @Test
    void updateUser_notFound_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> store.updateUser("nobody", c -> c));
    }

    @Test
    void initializeIfNeeded_createsDefaultAdmin() {
        Path newFile = tempDir.resolve("new-users.json");
        assertFalse(Files.exists(newFile));

        var newStore = createStore(newFile.toString());

        assertTrue(Files.exists(newFile));
        var users = newStore.loadAll();
        assertEquals(1, users.size());
        assertEquals("admin", users.getFirst().username());
        assertEquals("encoded:admin", users.getFirst().password());
        assertEquals(UserRole.ADMIN, users.getFirst().effectiveRole());
    }

    @Test
    void effectiveRole_returnsUser_whenRoleIsNull() {
        var creds = new UserCredentials("test", "pass", null, true);
        assertEquals(UserRole.USER, creds.effectiveRole());
    }

    @Test
    void writeUsersToFile_noTempFileRemains() throws IOException {
        store.saveAll(List.of(new UserCredentials("test", "pass", UserRole.USER, true)));

        try (var files = Files.list(tempDir)) {
            assertTrue(files.noneMatch(p -> p.toString().endsWith(".tmp")));
        }
    }

    @Test
    void writeUsersToFile_createsParentDirectory() {
        Path nested = tempDir.resolve("sub/dir/users.json");
        var nestedStore = createStore(nested.toString());

        assertTrue(Files.exists(nested));
        assertEquals(1, nestedStore.loadAll().size());
    }

    @Nested
    @EnabledOnOs({OS.LINUX, OS.MAC})
    @DisplayName("file permissions")
    class FilePermissions {

        private static final Set<PosixFilePermission> OWNER_ONLY =
                PosixFilePermissions.fromString("rw-------");

        @Test
        void seededFileIsOwnerOnly() throws IOException {
            assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(usersFile));
        }

        /**
         * Ключевой кейс: {@code ATOMIC_MOVE} переносит режим временного файла на целевой, поэтому
         * права теряются не при создании, а на первой же мутации.
         */
        @Test
        void permissionsSurviveMutations() throws IOException {
            store.addUser(new UserCredentials("bob", "pass", UserRole.USER, true));
            assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(usersFile));

            store.updateUser("bob", current ->
                    new UserCredentials(current.username(), "other", UserRole.ADMIN, true));
            assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(usersFile));

            store.removeUser("bob");
            assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(usersFile));
        }

        @Test
        void createdParentDirectoryIsOwnerOnly() throws IOException {
            Path nested = tempDir.resolve("created/users.json");
            createStore(nested.toString());

            assertEquals(PosixFilePermissions.fromString("rwx------"),
                    Files.getPosixFilePermissions(nested.getParent()));
        }

        /**
         * Каталог обычно общий — в Docker это том {@code /config} со storages.json и spill.
         * Сужать его права было бы выходом за рамки задачи.
         */
        @Test
        void existingParentDirectoryIsLeftAlone() throws IOException {
            Path shared = Files.createDirectory(tempDir.resolve("shared"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")));

            createStore(shared.resolve("users.json").toString());

            assertEquals(PosixFilePermissions.fromString("rwxr-xr-x"),
                    Files.getPosixFilePermissions(shared));
        }

        @Test
        void existingWorldReadableFileIsTightenedOnStartup() throws IOException {
            Path legacy = tempDir.resolve("legacy.json");
            Files.writeString(legacy, "[]");
            Files.setPosixFilePermissions(legacy, PosixFilePermissions.fromString("rw-r--r--"));

            createStore(legacy.toString());

            assertEquals(OWNER_ONLY, Files.getPosixFilePermissions(legacy));
        }
    }

    /**
     * Соседние свойства {@code onec.log.server.*-file} имеют bare-имена прямо в дефолтах, так что
     * users-file без каталога — рабочая конфигурация; {@code Files.createTempFile} на {@code null}
     * каталоге бросил бы NPE.
     */
    @Test
    void writeUsersToFile_worksWhenUsersFileHasNoDirectory() throws IOException {
        String bareName = "users-no-directory-test.json";
        Path inWorkingDirectory = Path.of(bareName).toAbsolutePath();
        Files.deleteIfExists(inWorkingDirectory);
        try {
            var bareStore = createStore(bareName);

            bareStore.addUser(new UserCredentials("bob", "pass", UserRole.USER, true));

            assertTrue(Files.exists(inWorkingDirectory));
            assertEquals(2, bareStore.loadAll().size());
        } finally {
            Files.deleteIfExists(inWorkingDirectory);
        }
    }

    @Test
    void toString_doesNotExposePassword() {
        var creds = new UserCredentials("admin", "secret-hash", UserRole.ADMIN, true);
        assertFalse(creds.toString().contains("secret-hash"));
        assertTrue(creds.toString().contains("admin"));
    }

    @Test
    void readUsersFromFile_migratesSingleObject() throws IOException {
        Path legacyFile = tempDir.resolve("legacy-users.json");
        Files.writeString(legacyFile, """
                {"username":"old","password":"pass"}""");

        var legacyStore = createStore(legacyFile.toString());

        var users = legacyStore.loadAll();
        assertEquals(1, users.size());
        assertEquals("old", users.getFirst().username());
        assertEquals(UserRole.ADMIN, users.getFirst().effectiveRole());
        assertTrue(users.getFirst().isEnabled());
    }

    private UserCredentialsStore createStore(String path) {
        SecurityProperties props = new SecurityProperties();
        props.setUsersFile(path);
        return new UserCredentialsStore(props, passwordEncoder, objectMapper);
    }
}
