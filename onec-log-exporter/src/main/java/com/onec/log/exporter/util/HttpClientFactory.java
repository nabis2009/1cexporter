package com.onec.log.exporter.util;

import com.onec.log.core.util.SslUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.onec.log.exporter.auth.AbstractStorageNode;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Shared factory for creating pre-configured {@link HttpClient} instances
 * and common HTTP authentication utilities.
 *
 * <p>Used by Logstash and Loki storage implementations to eliminate
 * code duplication for HTTP client creation and Basic authentication.
 */
public final class HttpClientFactory {

    private static final Logger log = LoggerFactory.getLogger(HttpClientFactory.class);

    private HttpClientFactory() {
    }

    /**
     * Creates an {@link HttpClient} with the given configuration.
     *
     * <p><strong>Thread Safety:</strong> This method is thread-safe.
     * Each invocation creates a new {@link HttpClient.Builder} instance,
     * ensuring isolation between concurrent calls.
     *
     * <p>When {@code sslVerificationEnabled} is {@code false},
     * an insecure {@link SSLContext} that trusts all certificates is applied.
     * If creating the insecure context fails (extremely unlikely at runtime),
     * a warning is logged and the client is built with the JVM default SSL context.
     *
     * @param sslVerificationEnabled whether to verify SSL certificates
     * @param connectTimeout the connection timeout for the HTTP client; must not be null
     * @param executor the executor for async operations; may be null (client uses its default)
     * @return the configured HTTP client
     * @throws NullPointerException if connectTimeout is null
     */
    public static HttpClient createHttpClient(boolean sslVerificationEnabled,
                                              Duration connectTimeout,
                                              Executor executor) {
        Objects.requireNonNull(connectTimeout, "connectTimeout must not be null");

        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(connectTimeout);

        if (executor != null) {
            builder.executor(executor);
        }

        if (!sslVerificationEnabled) {
            try {
                SSLContext sslContext = SslUtils.createInsecureSslContext();
                builder.sslContext(sslContext);
            } catch (NoSuchAlgorithmException | KeyManagementException e) {
                log.warn("Failed to create insecure SSL context: {}", e.getMessage());
            }
        }

        return builder.build();
    }

    /**
     * Creates an {@link HttpClient} using SSL settings from the given storage node.
     *
     * <p>Resolution order:
     * <ol>
     *   <li>If {@code sslVerificationEnabled} is false — insecure (trust all)</li>
     *   <li>If {@code truststorePath} is set — custom truststore</li>
     *   <li>Otherwise — JVM default SSL context</li>
     * </ol>
     *
     * @param node the storage node with SSL configuration
     * @param connectTimeout the connection timeout
     * @param executor optional executor; may be null
     * @return the configured HTTP client
     */
    public static HttpClient createHttpClient(AbstractStorageNode node,
                                              Duration connectTimeout,
                                              Executor executor) {
        Objects.requireNonNull(node, "node must not be null");
        Objects.requireNonNull(connectTimeout, "connectTimeout must not be null");

        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(connectTimeout);

        if (executor != null) {
            builder.executor(executor);
        }

        configureSslContext(builder, node);

        return builder.build();
    }

    private static void configureSslContext(HttpClient.Builder builder, AbstractStorageNode node) {
        if (!node.isSslVerificationEnabled()) {
            try {
                SSLContext sslContext = SslUtils.createInsecureSslContext();
                builder.sslContext(sslContext);
            } catch (NoSuchAlgorithmException | KeyManagementException e) {
                log.warn("Failed to create insecure SSL context: {}", e.getMessage());
            }
            return;
        }

        if (node.getTruststorePath() == null || node.getTruststorePath().isBlank()) {
            return;
        }

        Path path = Path.of(node.getTruststorePath());
        if (!Files.exists(path)) {
            throw new IllegalStateException("Truststore file not found: " + node.getTruststorePath());
        }
        try {
            char[] password = node.getTruststorePassword() != null
                    && !node.getTruststorePassword().isEmpty()
                    ? node.getTruststorePassword().toCharArray()
                    : null;
            SSLContext sslContext = SslUtils.createSslContext(path, password);
            builder.sslContext(sslContext);
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException(
                    "Failed to load truststore '" + node.getTruststorePath() + "': " + e.getMessage(), e);
        }
    }

    /**
     * Generates an HTTP Basic authentication header value.
     *
     * <p>Encodes {@code username:password} as Base64. Null username or password
     * is treated as an empty string.
     *
     * @param userName the username; may be null (treated as empty string)
     * @param password the password; may be null (treated as empty string)
     * @return the header value in the format {@code "Basic <base64-encoded-credentials>"}
     */
    public static String basicAuthHeader(String userName, String password) {
        String user = userName != null ? userName : "";
        String pass = password != null ? password : "";
        String credentials = user + ":" + pass;
        String encoded = Base64.getEncoder().encodeToString(
                credentials.getBytes(StandardCharsets.UTF_8));
        return "Basic " + encoded;
    }
}
