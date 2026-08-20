package com.onec.log.core.util;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link FieldEncryptor} (moved to {@code onec-log-core} in 2.5, task 8.5.1). Covers the
 * AES-256-GCM round-trip, the {@code {enc}} migration convention, key file generation/loading and the
 * authenticated-encryption failure modes.
 */
class FieldEncryptorTest {

    @TempDir
    Path tempDir;

    private FieldEncryptor newEncryptor() {
        return FieldEncryptor.forStoragesFile(tempDir.resolve("storages.json"));
    }

    @Test
    void encryptThenDecryptRoundTrips() {
        FieldEncryptor enc = newEncryptor();
        String plain = "p@ss w0rd — Юникод";
        String encrypted = enc.encrypt(plain);

        assertTrue(encrypted.startsWith("{enc}"), "encrypted value must carry the {enc} prefix");
        assertNotEquals(plain, encrypted);
        assertEquals(plain, enc.decrypt(encrypted));
    }

    @Test
    void encryptIsIdempotentForAlreadyEncryptedValue() {
        FieldEncryptor enc = newEncryptor();
        String once = enc.encrypt("secret");
        String twice = enc.encrypt(once);

        // Re-encrypting an already-{enc} value must NOT double-wrap it.
        assertEquals(once, twice);
        assertEquals("secret", enc.decrypt(twice));
    }

    @Test
    void samePlaintextProducesDifferentCiphertextButDecryptsBack() {
        FieldEncryptor enc = newEncryptor();
        String a = enc.encrypt("secret");
        String b = enc.encrypt("secret");

        // Random IV per call → distinct ciphertexts (no deterministic leak), both valid.
        assertNotEquals(a, b);
        assertEquals("secret", enc.decrypt(a));
        assertEquals("secret", enc.decrypt(b));
    }

    @Test
    void nullAndEmptyPassThroughUnchanged() {
        FieldEncryptor enc = newEncryptor();
        assertNull(enc.encrypt(null));
        assertNull(enc.decrypt(null));
        assertEquals("", enc.encrypt(""));
        assertEquals("", enc.decrypt(""));
    }

    @Test
    void decryptingPlainTextReturnsItUnchanged() {
        FieldEncryptor enc = newEncryptor();
        assertEquals("not-encrypted", enc.decrypt("not-encrypted"));
    }

    /**
     * Права выставлялись только при СОЗДАНИИ ключа, поэтому ключ, оставшийся от ранней версии,
     * перенесённый с другой машины или распакованный из архива, мог годами лежать читаемым всем.
     */
    @Test
    void forStoragesFileTightensPermissionsOfExistingKey() throws Exception {
        Path storages = tempDir.resolve("storages.json");
        Path keyFile = tempDir.resolve(".storages.key");

        FieldEncryptor first = FieldEncryptor.forStoragesFile(storages);
        String encrypted = first.encrypt("secret");

        PosixFileAttributeView posix = Files.getFileAttributeView(keyFile, PosixFileAttributeView.class);
        Assumptions.assumeTrue(posix != null, "POSIX-права недоступны на этой файловой системе");

        // Имитируем ключ, созданный до появления ограничения прав
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-r--r--"));

        FieldEncryptor second = FieldEncryptor.forStoragesFile(storages);

        assertEquals(PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(keyFile),
                "права существующего ключа должны быть приведены к owner-only");
        assertEquals("secret", second.decrypt(encrypted),
                "ужесточение прав не должно ломать чтение ключа");
    }

    @Test
    void forStoragesFileGeneratesKeyFileThenReloadsSameKey() throws Exception {
        Path storages = tempDir.resolve("storages.json");
        Path keyFile = tempDir.resolve(".storages.key");

        FieldEncryptor first = FieldEncryptor.forStoragesFile(storages);
        assertTrue(Files.exists(keyFile), "key file must be generated on first use");

        // Owner-only permissions on POSIX file systems.
        PosixFileAttributeView posix = Files.getFileAttributeView(keyFile, PosixFileAttributeView.class);
        if (posix != null) {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(keyFile);
            assertEquals(PosixFilePermissions.fromString("rw-------"), perms,
                    "key file must be owner read/write only");
        }

        String encrypted = first.encrypt("secret");

        // A second instance must load the SAME persisted key and decrypt the first instance's value.
        FieldEncryptor second = FieldEncryptor.forStoragesFile(storages);
        assertEquals("secret", second.decrypt(encrypted));
    }

    @Test
    void corruptedEncryptedValueThrows() {
        FieldEncryptor enc = newEncryptor();
        // {enc} prefix but payload too short to contain IV + ciphertext.
        assertThrows(IllegalStateException.class, () -> enc.decrypt("{enc}AAAA"));
    }

    @Test
    void decryptWithDifferentKeyFails() {
        FieldEncryptor encA = FieldEncryptor.forStoragesFile(tempDir.resolve("a/storages.json"));
        FieldEncryptor encB = FieldEncryptor.forStoragesFile(tempDir.resolve("b/storages.json"));
        String encrypted = encA.encrypt("secret");

        // Different key directory → different key → GCM auth-tag verification fails.
        assertNotEquals(encrypted, encB.encrypt("secret"));
        assertThrows(IllegalStateException.class, () -> encB.decrypt(encrypted));
    }
}
