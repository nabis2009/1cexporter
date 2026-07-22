package com.onec.log.server.security;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.CollectionType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.onec.log.server.config.SecurityProperties;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

@Component
public class UserCredentialsStore {

    private static final Logger log = LoggerFactory.getLogger(UserCredentialsStore.class);

    private final Path usersFile;
    private final JsonMapper objectMapper;
    private final PasswordEncoder passwordEncoder;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final AtomicReference<List<UserCredentials>> cache = new AtomicReference<>();

    public UserCredentialsStore(SecurityProperties securityProperties,
                                PasswordEncoder passwordEncoder,
                                JsonMapper objectMapper) {
        this.usersFile = Path.of(securityProperties.getUsersFile());
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder);
        this.objectMapper = Objects.requireNonNull(objectMapper);
        initializeIfNeeded();
    }

    @SuppressWarnings("java:S6437") // Default password is intentional for first-time setup
    private static final String DEFAULT_ADMIN_PASSWORD = "admin";

    private void initializeIfNeeded() {
        if (!Files.exists(usersFile)) {
            log.warn("Users file not found at {}, creating with default credentials (admin/admin). "
                    + "Please change the default password after first login!", usersFile.toAbsolutePath());
            var defaultAdmin = UserCredentials.defaultAdmin(passwordEncoder.encode(DEFAULT_ADMIN_PASSWORD));
            saveAll(List.of(defaultAdmin));
        } else {
            migrateIfNeeded();
        }
    }

    private void migrateIfNeeded() {
        lock.writeLock().lock();
        try {
            var content = Files.readString(usersFile).trim();
            if (!content.startsWith("[")) {
                var single = objectMapper.readValue(content, UserCredentials.class);
                var migrated = new UserCredentials(
                        single.username(),
                        single.password(),
                        single.role() == null ? UserRole.ADMIN : single.role(),
                        !Boolean.FALSE.equals(single.enabled())
                );
                writeUsersToFile(List.of(migrated));
                this.cache.set(null);
                log.info("Migrated users file from single-object to array format: {}", usersFile.toAbsolutePath());
            }
        } catch (Exception e) {
            log.error("Failed to check/migrate users file format: {}", usersFile.toAbsolutePath(), e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public List<UserCredentials> loadAll() {
        List<UserCredentials> cached = this.cache.get();
        if (cached != null) {
            return cached;
        }
        lock.writeLock().lock();
        try {
            cached = this.cache.get();
            if (cached != null) {
                return cached;
            }
            cached = List.copyOf(readUsersFromFile());
            this.cache.set(cached);
            return cached;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to read users file: " + usersFile.toAbsolutePath(), e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Optional<UserCredentials> findByUsername(String username) {
        Objects.requireNonNull(username, "username must not be null");
        return loadAll().stream()
                .filter(u -> u.username().equals(username))
                .findFirst();
    }

    public UserCredentials load() {
        var users = loadAll();
        if (users.isEmpty()) {
            throw new IllegalStateException("No users found in: " + usersFile.toAbsolutePath());
        }
        return users.getFirst();
    }

    public void addUser(UserCredentials credentials) {
        lock.writeLock().lock();
        try {
            var users = new ArrayList<>(readUsersFromFile());
            boolean exists = users.stream()
                    .anyMatch(u -> u.username().equals(credentials.username()));
            if (exists) {
                throw new IllegalArgumentException("User already exists: " + credentials.username());
            }
            users.add(credentials);
            writeUsersToFile(users);
            this.cache.set(null);
            log.debug("User added: {}", credentials.username());
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to add user to: " + usersFile.toAbsolutePath(), e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void removeUser(String username) {
        removeUser(username, _ -> true);
    }

    public void removeUser(String username, Predicate<List<UserCredentials>> precondition) {
        lock.writeLock().lock();
        try {
            var users = new ArrayList<>(readUsersFromFile());
            if (!precondition.test(users)) {
                throw new IllegalStateException("Precondition failed for removing user: " + username);
            }
            boolean removed = users.removeIf(u -> u.username().equals(username));
            if (!removed) {
                throw new IllegalArgumentException("User not found: " + username);
            }
            writeUsersToFile(users);
            this.cache.set(null);
            log.debug("User removed: {}", username);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to remove user from: " + usersFile.toAbsolutePath(), e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public UserCredentials updateUser(String username, UnaryOperator<UserCredentials> updater) {
        return updateUser(username, (current, _) -> updater.apply(current));
    }

    public UserCredentials updateUser(String username,
                                       BiFunction<UserCredentials, List<UserCredentials>, UserCredentials> updater) {
        lock.writeLock().lock();
        try {
            var users = new ArrayList<>(readUsersFromFile());
            UserCredentials updated = null;
            for (int i = 0; i < users.size(); i++) {
                if (users.get(i).username().equals(username)) {
                    updated = updater.apply(users.get(i), users);
                    users.set(i, updated);
                    break;
                }
            }
            if (updated == null) {
                throw new IllegalArgumentException("User not found: " + username);
            }
            writeUsersToFile(users);
            this.cache.set(null);
            log.debug("User updated: {}", username);
            return updated;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to update user in: " + usersFile.toAbsolutePath(), e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public UserCredentials update(UnaryOperator<UserCredentials> updater) {
        var users = loadAll();
        if (users.isEmpty()) {
            throw new IllegalStateException("No users found in: " + usersFile.toAbsolutePath());
        }
        return updateUser(users.getFirst().username(), updater);
    }

    public void saveAll(List<UserCredentials> credentials) {
        lock.writeLock().lock();
        try {
            writeUsersToFile(credentials);
            this.cache.set(null);
            log.debug("User credentials saved to {}", usersFile.toAbsolutePath());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to write users file: " + usersFile.toAbsolutePath(), e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private List<UserCredentials> readUsersFromFile() {
        CollectionType listType = objectMapper.getTypeFactory()
                .constructCollectionType(List.class, UserCredentials.class);
        return objectMapper.readValue(usersFile.toFile(), listType);
    }

    private void writeUsersToFile(List<UserCredentials> users) throws IOException {
        ensureParentDirectoryExists();
        Path tempFile = usersFile.resolveSibling(usersFile.getFileName() + ".tmp");
        try {
            byte[] content = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(users);
            Files.write(tempFile, content);
            atomicMove(tempFile);
        } finally {
            deleteTempFileSilently(tempFile);
        }
    }

    private void atomicMove(Path tempFile) throws IOException {
        try {
            Files.move(tempFile, usersFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException _) {
            log.debug("Atomic move not supported for users file, falling back to regular move");
            Files.move(tempFile, usersFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTempFileSilently(Path tempFile) {
        try {
            Files.deleteIfExists(tempFile);
        } catch (IOException _) {
            // temp file cleanup is best-effort
        }
    }

    private void ensureParentDirectoryExists() throws IOException {
        Path parent = usersFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }
}
