package com.onec.log.exporter.util;

import com.onec.log.core.util.SslUtils;
import com.onec.log.exporter.auth.AbstractStorageNode;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.security.GeneralSecurityException;
import java.util.Objects;

/**
 * Shared truststore loading for all storage backends in {@code onec-log-exporter}.
 *
 * <p>Consolidates truststore existence checks, empty-password normalization, and error wrapping
 * so Elasticsearch, OpenSearch, Logstash, Loki, Alloy, and VictoriaLogs behave identically
 * (GitLab #157).
 */
public final class StorageSslUtils {

    private StorageSslUtils() {
    }

    /**
     * Returns {@code true} when the storage node has a non-blank truststore path configured.
     */
    public static boolean hasTruststore(AbstractStorageNode node) {
        return node != null && node.getTruststorePath() != null && !node.getTruststorePath().isBlank();
    }

    /**
     * Loads an {@link SSLContext} from the truststore configured on the given node.
     *
     * <p>Treats {@code null} and empty ({@code ""}) passwords identically via
     * {@link SslUtils#createSslContext(String, String)}, applying format defaults
     * ({@code "changeit"} for JKS, empty for PKCS12, ignored for PEM).
     *
     * @param node storage node with a non-blank {@code truststorePath}
     * @return configured {@link SSLContext}
     * @throws IllegalStateException if the truststore file is missing or cannot be loaded
     */
    public static SSLContext loadTruststore(AbstractStorageNode node) {
        Objects.requireNonNull(node, "node must not be null");
        String truststorePath = node.getTruststorePath();
        if (truststorePath == null || truststorePath.isBlank()) {
            throw new IllegalArgumentException("Node truststorePath must not be null or blank");
        }
        try {
            return SslUtils.createSslContext(truststorePath, node.getTruststorePassword());
        } catch (NoSuchFileException e) {
            throw new IllegalStateException("Truststore file not found: " + truststorePath, e);
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException(
                    "Failed to load truststore '" + truststorePath + "': " + e.getMessage(), e);
        }
    }
}
