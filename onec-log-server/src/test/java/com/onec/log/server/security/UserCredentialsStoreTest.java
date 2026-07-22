package com.onec.log.server.security;

import com.onec.log.server.config.SecurityProperties;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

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
