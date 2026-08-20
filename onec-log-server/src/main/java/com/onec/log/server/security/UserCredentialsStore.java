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
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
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

    private static final String TEMP_FILE_PREFIX = "users";
    private static final String TEMP_FILE_SUFFIX = ".tmp";

    /** Younger temporary files may belong to another instance sharing the directory. */
    private static final Duration STALE_TEMP_FILE_AGE = Duration.ofMinutes(10);

    private void initializeIfNeeded() {
        deleteStaleTempFiles(parentDirectory());
        if (!Files.exists(usersFile)) {
            log.warn("Users file not found at {}, creating with default credentials (admin/admin). "
                    + "Please change the default password after first login!", usersFile.toAbsolutePath());
            var defaultAdmin = UserCredentials.defaultAdmin(passwordEncoder.encode(DEFAULT_ADMIN_PASSWORD));
            saveAll(List.of(defaultAdmin));
        } else {
            // Upgrade path: a file written by an earlier version carries the umask permissions and
            // is never re-created on its own, so nothing else would ever narrow it.
            RestrictedFiles.restrictExisting(usersFile);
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

    /**
     * Writes through a temporary file whose permissions are set at creation time.
     *
     * <p>Both details matter. {@code Files.write} on a fresh path creates it under the umask —
     * typically {@code 0644}, i.e. world-readable BCrypt hashes — and {@code ATOMIC_MOVE} then
     * carries that mode onto the target, so tightening the target afterwards would leave a window.
     * The temporary name is unique rather than a fixed {@code users.json.tmp} sibling: a leftover
     * from a killed process would otherwise donate its own permissions to the new file.
     */
    private void writeUsersToFile(List<UserCredentials> users) throws IOException {
        Path directory = parentDirectory();
        ensureParentDirectoryExists(directory);
        Path tempFile = RestrictedFiles.createTempFile(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX);
        try {
            byte[] content = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(users);
            Files.write(tempFile, content);
            atomicMove(tempFile);
        } finally {
            deleteTempFileSilently(tempFile);
        }
    }

    /**
     * The users file may be configured as a bare name ({@code users.json}) — the defaults of the
     * neighbouring {@code onec.log.server.*-file} properties are exactly that — in which case
     * {@code getParent()} is {@code null} and {@code Files.createTempFile} would throw. Resolving
     * against the working directory first keeps that configuration working.
     */
    private Path parentDirectory() {
        Path parent = usersFile.toAbsolutePath().getParent();
        return parent != null ? parent : Path.of(".");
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

    private void ensureParentDirectoryExists(Path directory) throws IOException {
        RestrictedFiles.createDirectories(directory);
    }

    /**
     * Removes temporary files abandoned by a killed process. Only files older than
     * {@link #STALE_TEMP_FILE_AGE} are touched: the directory can be shared with another instance
     * (a {@code /config} volume mounted into two containers), and deleting a sibling's temporary
     * file mid-write would break its {@code move}.
     */
    private void deleteStaleTempFiles(Path directory) {
        Instant threshold = Instant.now().minus(STALE_TEMP_FILE_AGE);
        try (DirectoryStream<Path> stale =
                     Files.newDirectoryStream(directory, TEMP_FILE_PREFIX + "*" + TEMP_FILE_SUFFIX)) {
            for (Path candidate : stale) {
                if (Files.getLastModifiedTime(candidate).toInstant().isBefore(threshold)) {
                    Files.deleteIfExists(candidate);
                    log.info("Removed stale users file temporary: {}", candidate.toAbsolutePath());
                }
            }
        } catch (IOException e) {
            log.debug("Could not scan {} for stale temporary files: {}", directory, e.toString());
        }
    }
}
