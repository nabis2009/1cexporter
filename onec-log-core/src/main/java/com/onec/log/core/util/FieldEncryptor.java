package com.onec.log.core.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/**
 * AES-GCM field-level encryptor for sensitive storage credentials.
 *
 * <p>Encrypted values are prefixed with {@code {enc}} to distinguish from plain text,
 * allowing transparent migration of existing unencrypted storages.json files.
 *
 * <p>The encryption key is loaded from a key file alongside the storages file.
 * If the key file does not exist, a random 256-bit key is generated and persisted.
 */
public final class FieldEncryptor {

    private static final Logger log = LoggerFactory.getLogger(FieldEncryptor.class);

    private static final String ENCRYPTED_PREFIX = "{enc}";
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int KEY_LENGTH = 32;

    private final SecretKey secretKey;
    private final SecureRandom secureRandom = new SecureRandom();

    FieldEncryptor(SecretKey secretKey) {
        this.secretKey = secretKey;
    }

    /**
     * Escape hatch for {@link #forStoragesFile}: set {@code -Donec.log.security.allow-key-regeneration=true}
     * to start with a fresh key even though the storages file still holds unreadable {@code {enc}} values.
     */
    public static final String ALLOW_KEY_REGENERATION_PROPERTY = "onec.log.security.allow-key-regeneration";

    /**
     * Loads (or generates) the key that sits next to {@code storagesFile}.
     *
     * <p>Generating a key is only legitimate on a first start. If the storages file already contains
     * {@code {enc}} values and the key is gone, a fresh key would decrypt none of them: the failure
     * would surface much later, as a decrypt error on the first connection attempt, long after the
     * cause. Fail here instead, naming the file and the number of unreadable fields.
     *
     * @throws IllegalStateException if the key is missing while encrypted values exist and
     *                               {@link #ALLOW_KEY_REGENERATION_PROPERTY} is not set
     */
    public static FieldEncryptor forStoragesFile(Path storagesFile) {
        Path keyFile = storagesFile.resolveSibling(".storages.key");
        if (!Files.exists(keyFile)) {
            failOnOrphanedSecrets(storagesFile, keyFile);
        }
        byte[] keyBytes = loadOrGenerateKey(keyFile);
        return new FieldEncryptor(new SecretKeySpec(keyBytes, "AES"));
    }

    private static void failOnOrphanedSecrets(Path storagesFile, Path keyFile) {
        if (Boolean.getBoolean(ALLOW_KEY_REGENERATION_PROPERTY) || !Files.exists(storagesFile)) {
            return;
        }
        int encrypted;
        try {
            encrypted = countOccurrences(Files.readString(storagesFile), '"' + ENCRYPTED_PREFIX);
        } catch (IOException e) {
            // Unreadable storages file is a separate problem; let the normal load path report it.
            log.debug("Could not inspect {} for encrypted values: {}", storagesFile, e.getMessage());
            return;
        }
        if (encrypted == 0) {
            return;
        }
        throw new IllegalStateException(
                "Encryption key " + keyFile + " is missing, but " + storagesFile + " still holds "
                        + encrypted + " encrypted field(s). Generating a new key would make them"
                        + " permanently unreadable. Restore the key file from backup, or clear those"
                        + " fields and re-enter the secrets, or start once with -D"
                        + ALLOW_KEY_REGENERATION_PROPERTY + "=true to accept the loss.");
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    public String encrypt(String plainText) {
        if (plainText == null || plainText.isEmpty()) {
            return plainText;
        }
        if (isEncrypted(plainText)) {
            return plainText;
        }
        try {
            byte[] iv = new byte[GCM_IV_LENGTH];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));

            byte[] cipherText = cipher.doFinal(plainText.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            byte[] combined = new byte[iv.length + cipherText.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(cipherText, 0, combined, iv.length, cipherText.length);

            return ENCRYPTED_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt field", e);
        }
    }

    public String decrypt(String encryptedText) {
        if (encryptedText == null || encryptedText.isEmpty()) {
            return encryptedText;
        }
        // Deliberately the raw prefix, not isEncrypted(): a {enc} value that fails the predicate is
        // either the pre-fix plain-text leak or a truncated/tampered ciphertext, and the two are
        // indistinguishable. Returning it as-is would hand a corrupted secret to the backend as if it
        // were a password; failing loudly keeps the existing "Corrupted encrypted value" contract.
        // The leak itself is fixed on the encrypt() side, where such a value now gets encrypted.
        if (!encryptedText.startsWith(ENCRYPTED_PREFIX)) {
            return encryptedText;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(encryptedText.substring(ENCRYPTED_PREFIX.length()));
            if (combined.length <= GCM_IV_LENGTH) {
                throw new IllegalStateException("Corrupted encrypted value: data too short");
            }

            byte[] iv = new byte[GCM_IV_LENGTH];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_LENGTH);

            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));

            byte[] plainBytes = cipher.doFinal(combined, GCM_IV_LENGTH, combined.length - GCM_IV_LENGTH);
            return new String(plainBytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // IllegalArgumentException comes from Base64. Since this method matches on the bare prefix,
            // the input here is either a damaged ciphertext or plain text that happens to start with
            // {enc} — indistinguishable, hence the deliberate failure rather than a guess. Callers that
            // must survive an undecryptable field catch this and keep the stored value untouched.
            throw new IllegalStateException("Failed to decrypt field", e);
        }
    }

    /**
     * Tells a real ciphertext from plain text that merely starts with the {@code {enc}} literal.
     *
     * <p>The prefix alone is not a marker: a genuine password of {@code {enc}...} used to be returned
     * unencrypted by {@link #encrypt} and then blew up in {@link #decrypt}.
     *
     * <p>The length bound is the full ciphertext minimum — {@code IV + 1 byte of data + GCM tag} —
     * not just {@code IV + 1}. GCM appends a 16-byte tag, so anything shorter than 29 bytes cannot be
     * output of this class; a bound of {@code IV + 1} would have waved through every {@code {enc}}
     * password whose Base64 payload lands in 13..28 bytes, which is most passwords of ordinary
     * length. {@code encrypt} stays idempotent — real ciphertext always clears the bound.
     *
     * <p>Used by {@link #encrypt} and by callers deciding whether a stored field still needs
     * encrypting. Not used by {@link #decrypt} — see the comment there.
     *
     * <p><b>Known residual hole.</b> This is still a guess made from the value itself: a real password
     * of {@code {enc}} followed by 40 or more valid Base64 characters passes the bound, so
     * {@link #encrypt} returns it untouched, it is stored in the clear, and no re-encryption pass picks
     * it up afterwards — {@code isPlainText} says false. Unlikely, but silent when it happens, and the
     * length bound cannot close it, only narrow it. Closing it means not guessing at all: a versioned
     * envelope ({@code {enc:1}}) or an explicit per-field flag, which is a storage-format change and
     * therefore its own task.
     */
    public static boolean isEncrypted(String value) {
        if (value == null || !value.startsWith(ENCRYPTED_PREFIX)) {
            return false;
        }
        try {
            int decoded = Base64.getDecoder().decode(value.substring(ENCRYPTED_PREFIX.length())).length;
            return decoded > GCM_IV_LENGTH + GCM_TAG_BITS / 8;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    /**
     * Creates {@code keyFile} with owner-only permissions atomically: a writeString-then-chmod sequence
     * would leave the key world-readable (default umask) for the window between the two calls. Falls back
     * to a plain create on platforms without POSIX permission support (Windows).
     */
    private static void createRestrictedKeyFile(Path keyFile) throws IOException {
        try {
            Files.createFile(keyFile, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException _) {
            Files.createFile(keyFile); // Windows — POSIX permissions not supported
        }
    }

    /**
     * Приводит права уже существующего ключа к {@code rw-------} и предупреждает о слишком
     * открытой родительской директории.
     *
     * <p>{@link #createRestrictedKeyFile} ставит права только в момент создания, поэтому ключ,
     * созданный ранней версией, перенесённый с другой машины или распакованный из архива, мог
     * оставаться читаемым всей группе или всем. Права директории проверяются отдельно: {@code 0600}
     * на файле внутри {@code 0777} директории от подмены не спасает — файл можно удалить и
     * заменить своим.
     *
     * <p>Отказ здесь не должен ронять старт: на не-POSIX файловых системах (Windows) операция
     * невозможна в принципе, а на смонтированных томах может быть запрещена. Поэтому любая
     * неудача — предупреждение с полным путём, а не исключение.
     */
    private static void enforceRestrictedPermissions(Path keyFile) {
        try {
            Set<PosixFilePermission> current = Files.getPosixFilePermissions(keyFile);
            Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rw-------");
            if (!current.equals(ownerOnly)) {
                log.warn("Encryption key {} had permissions {} — tightening to rw-------",
                        keyFile, PosixFilePermissions.toString(current));
                Files.setPosixFilePermissions(keyFile, ownerOnly);
            }

            Path parent = keyFile.toAbsolutePath().getParent();
            if (parent != null) {
                Set<PosixFilePermission> parentPerms = Files.getPosixFilePermissions(parent);
                if (parentPerms.contains(PosixFilePermission.OTHERS_WRITE)
                        || parentPerms.contains(PosixFilePermission.GROUP_WRITE)) {
                    log.warn("Directory {} holding the encryption key is writable beyond its owner ({}). "
                                    + "Owner-only permissions on the key itself do not prevent replacing it.",
                            parent, PosixFilePermissions.toString(parentPerms));
                }
            }
        } catch (UnsupportedOperationException _) {
            log.debug("POSIX permissions not supported for {} — skipping permission check", keyFile);
        } catch (IOException | SecurityException e) {
            log.warn("Could not verify or tighten permissions of encryption key {}: {}",
                    keyFile, e.toString());
        }
    }

    private static byte[] loadOrGenerateKey(Path keyFile) {
        if (Files.exists(keyFile)) {
            enforceRestrictedPermissions(keyFile);
            try {
                byte[] encoded = Files.readString(keyFile).trim().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                byte[] key = Base64.getDecoder().decode(encoded);
                if (key.length != KEY_LENGTH) {
                    throw new IllegalStateException("Invalid key length in " + keyFile + ": expected "
                            + KEY_LENGTH + " bytes, got " + key.length);
                }
                log.debug("Loaded encryption key from {}", keyFile);
                return key;
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read encryption key from " + keyFile, e);
            }
        }

        byte[] key = new byte[KEY_LENGTH];
        new SecureRandom().nextBytes(key);
        try {
            Path parent = keyFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            createRestrictedKeyFile(keyFile);
            Files.writeString(keyFile, Base64.getEncoder().encodeToString(key) + "\n");
            log.info("Generated new encryption key: {}", keyFile);
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write encryption key to " + keyFile, e);
        }
    }
}
