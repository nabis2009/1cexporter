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
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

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

    public static FieldEncryptor forStoragesFile(Path storagesFile) {
        Path keyFile = storagesFile.resolveSibling(".storages.key");
        byte[] keyBytes = loadOrGenerateKey(keyFile);
        return new FieldEncryptor(new SecretKeySpec(keyBytes, "AES"));
    }

    public String encrypt(String plainText) {
        if (plainText == null || plainText.isEmpty()) {
            return plainText;
        }
        if (plainText.startsWith(ENCRYPTED_PREFIX)) {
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
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to decrypt field", e);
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

    private static byte[] loadOrGenerateKey(Path keyFile) {
        if (Files.exists(keyFile)) {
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
