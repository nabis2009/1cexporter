package com.onec.log.manager;

import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Composite key for identifying an exporter by its info base path and optional storage ID.
 *
 * <p>When {@code storageId} is non-null, the key is formatted as {@code "path|storageId"}.
 * When {@code storageId} is null, the key is just the path (backward compatibility).
 */
public record ExporterKey(String path, @Nullable String storageId) {

    static final String SEPARATOR = "|";

    /** Hex length of the storage qualifier: 64 bits of SHA-256, enough to avoid practical collisions. */
    static final int QUALIFIER_HEX_LENGTH = 16;

    public ExporterKey {
        Objects.requireNonNull(path, "path must not be null");
        if (path.contains(SEPARATOR)) {
            throw new IllegalArgumentException("path must not contain separator '" + SEPARATOR + "'");
        }
        if (storageId != null && storageId.contains(SEPARATOR)) {
            throw new IllegalArgumentException("storageId must not contain separator '" + SEPARATOR + "'");
        }
    }

    /**
     * Returns the composite key string representation.
     *
     * @return {@code "path|storageId"} if storageId is non-null, otherwise just {@code "path"}
     */
    public String toKey() {
        return storageId != null ? path + SEPARATOR + storageId : path;
    }

    /**
     * Returns a stable per-exporter isolation discriminator derived deterministically from
     * {@code (path, storageId)} as the first {@value #QUALIFIER_HEX_LENGTH} hex chars of
     * {@code SHA-256(path "|" storageId)}.
     *
     * <p>Unlike {@code storageId} (which identifies the target storage backend and is shared
     * when several info bases export the same {@code databaseName} to one backend), this value
     * is unique per exporter because the info base {@code path} always differs. It is stable
     * across restarts (derived purely from the configured path string), and safe for use in
     * index names, document ids, stream labels and file names (lowercase hex only).
     *
     * <p>Consumers compose it with the {@code databaseName} (e.g. {@code db + "_" + qualifier});
     * it intentionally does not embed the database name itself.
     *
     * @return 16-char lowercase hex discriminator
     */
    public String storageQualifier() {
        String raw = path + SEPARATOR + (storageId != null ? storageId : "");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, QUALIFIER_HEX_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    /**
     * Extracts the path portion from a composite key string.
     *
     * @param compositeKey the composite key (may or may not contain separator)
     * @return the path portion
     */
    public static String path(String compositeKey) {
        int idx = compositeKey.indexOf(SEPARATOR);
        return idx >= 0 ? compositeKey.substring(0, idx) : compositeKey;
    }

    /**
     * Extracts the storage ID portion from a composite key string.
     *
     * <p>Путь разрешения хранилища для ключа без живой сессии: когда цикл экспортёра вышел,
     * {@link ExportersManager} уже вычистил карту {@link ExportersManager#exporterStorageIds}, и ключ остаётся
     * единственным местом, где сохранилось, в какое хранилище этот экспортёр просили писать.
     * Без него отказавший экспортёр показывал бы в интерфейсе глобально активное хранилище —
     * то есть не то, которого у него нет.
     *
     * @param compositeKey the composite key (may or may not contain separator)
     * @return the storage ID, or null if the key has no separator
     */
    public static @Nullable String storageId(String compositeKey) {
        int idx = compositeKey.indexOf(SEPARATOR);
        return idx >= 0 ? compositeKey.substring(idx + 1) : null;
    }

    /**
     * Checks whether the given key contains the separator and thus represents a composite key.
     *
     * @param key the key to check
     * @return true if the key contains the separator
     */
    public static boolean isComposite(String key) {
        return key.contains(SEPARATOR);
    }

    /**
     * Область операции оператора покрывает ключ: композитный ключ — только самого себя, голый путь —
     * себя и все композитные ключи этого пути.
     *
     * <p>Одно правило на остановку, снятие подавления и явный старт: «Стоп» и «Старт» по пути
     * обязаны задевать один и тот же набор экспортёров.
     *
     * @param scope композитный ключ или путь инфобазы, указанный оператором
     * @param key   ключ экспортёра
     * @return {@code true}, если {@code key} попадает в {@code scope}
     */
    public static boolean covers(String scope, String key) {
        return isComposite(scope) ? key.equals(scope) : path(key).equals(scope);
    }
}
