package com.onec.log.exporter.opensearch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.onec.log.core.util.ReleasableResource;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.core.util.SslUtils;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHeader;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Factory for creating and managing OpenSearch client connections.
 *
 * <p>Encapsulates the connection logic (round-robin node selection, authentication,
 * ping verification, exponential backoff) used by {@link OpenSearchStorage}
 * and {@link OpenSearchEventLogQueryService}.
 *
 * <p>Also provides shared utility methods like {@link #fixIndexName(String)} for index name
 * sanitization across all OpenSearch components.
 */
public final class OpenSearchClientFactory {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchClientFactory.class);
    private static final int MIN_CONNECTION_ATTEMPTS = 10;
    private static final int NODE_RETRY_MULTIPLIER = 3;
    private static final long DEFAULT_MAX_RETRY_TIMEOUT_MS = 30_000L;
    private static final long BASE_DELAY_MS = 1000;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private OpenSearchClientFactory() {
    }

    /**
     * Attempts to connect to one of the provided OpenSearch nodes using round-robin selection.
     *
     * @param nodes           list of nodes to connect to
     * @param maxRetryTimeout maximum timeout for connection attempts
     * @param nodeCounter     shared atomic counter for round-robin node selection
     * @param logPrefix       prefix for log messages to distinguish callers
     * @return a connected {@link ConnectedClient} containing async client and transport
     * @throws OpenSearchStorageException if connection to all nodes fails
     */
    public static ConnectedClient connect(List<OpenSearchNode> nodes,
                                          Duration maxRetryTimeout,
                                          AtomicInteger nodeCounter,
                                          String logPrefix) {
        int attempts = 0;
        int maxAttempts = Math.max(MIN_CONNECTION_ATTEMPTS, nodes.size() * NODE_RETRY_MULTIPLIER);

        while (attempts < maxAttempts) {
            if (Thread.currentThread().isInterrupted()) {
                throw new OpenSearchStorageException(logPrefix + ": connection interrupted");
            }

            ConnectedClient result = tryConnectToNode(nodes, nodeCounter, logPrefix);
            if (result != null) {
                return result;
            }

            attempts++;
            if (attempts < maxAttempts) {
                sleepWithBackoff(attempts - 1, maxRetryTimeout);
            }
        }

        throw new OpenSearchStorageException(
                "Failed to connect to any of " + nodes.size() + " OpenSearch nodes (" + logPrefix + ")");
    }

    private static ConnectedClient tryConnectToNode(List<OpenSearchNode> nodes,
                                                    AtomicInteger nodeCounter,
                                                    String logPrefix) {
        int index = (nodeCounter.getAndIncrement() & 0x7FFFFFFF) % nodes.size();
        OpenSearchNode candidateNode = nodes.get(index);

        String hostUrl = candidateNode.getHost();
        log.info("{} trying to connect to {}", logPrefix, hostUrl);

        try {
            HttpHost httpHost = HttpHost.create(hostUrl);
            ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder
                    .builder(httpHost)
                    .setMapper(new JacksonJsonpMapper(MAPPER));

            configureAuthentication(builder, candidateNode);

            try (var transportHolder = new ReleasableResource<>(builder.build())) {
                OpenSearchTransport localTransport = transportHolder.get();
                OpenSearchClient localSyncClient = new OpenSearchClient(localTransport);
                OpenSearchAsyncClient localAsyncClient = new OpenSearchAsyncClient(localTransport);

                boolean isAlive = localSyncClient.ping().value();
                if (isAlive) {
                    log.info("{} successfully connected to {}", logPrefix, hostUrl);
                    return new ConnectedClient(localAsyncClient, localSyncClient, transportHolder.release());
                } else {
                    log.warn("Ping failed for {}", hostUrl);
                }
            }
        } catch (Exception e) {
            if (e.getCause() instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("Failed to connect to {}: {}", hostUrl, e.getMessage());
        }

        return null;
    }

    public static void configureAuthentication(ApacheHttpClient5TransportBuilder builder, OpenSearchNode node) {
        PoolingAsyncClientConnectionManager connectionManager = buildSslConnectionManager(node);
        try {
            BasicCredentialsProvider credentialsProvider = buildCredentialsProvider(node);
            List<BasicHeader> defaultHeaders = buildApiKeyHeaders(node);

            if (connectionManager != null || credentialsProvider != null || !defaultHeaders.isEmpty()) {
                builder.setHttpClientConfigCallback(httpClientBuilder -> {
                    applyHttpClientConfig(httpClientBuilder, connectionManager, credentialsProvider, defaultHeaders);
                    return httpClientBuilder;
                });
            }
        } catch (Exception e) {
            if (connectionManager != null) {
                connectionManager.close();
            }
            throw e;
        }
    }

    private static BasicCredentialsProvider buildCredentialsProvider(OpenSearchNode node) {
        if (node.getAuthenticationType() != AuthenticationType.BASIC) {
            return null;
        }
        var credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(
                new AuthScope(null, -1),
                new UsernamePasswordCredentials(
                        node.getUserName() != null ? node.getUserName() : "",
                        node.getPassword() != null ? node.getPassword().toCharArray() : new char[0]
                )
        );
        return credentialsProvider;
    }

    private static List<BasicHeader> buildApiKeyHeaders(OpenSearchNode node) {
        if (node.getAuthenticationType() != AuthenticationType.API_KEY) {
            return List.of();
        }
        if (node.getId() == null || node.getApiKey() == null) {
            throw new IllegalArgumentException(
                    "API_KEY authentication requires non-null id and apiKey");
        }
        String apiKeyAuth = "ApiKey " + Base64.getEncoder().encodeToString(
                (node.getId() + ":" + node.getApiKey()).getBytes(StandardCharsets.UTF_8));
        return List.of(new BasicHeader("Authorization", apiKeyAuth));
    }

    private static void applyHttpClientConfig(
            org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder httpClientBuilder,
            PoolingAsyncClientConnectionManager connectionManager,
            BasicCredentialsProvider credentialsProvider,
            List<BasicHeader> defaultHeaders) {
        if (connectionManager != null) {
            httpClientBuilder.setConnectionManager(connectionManager);
        }
        if (credentialsProvider != null) {
            httpClientBuilder.setDefaultCredentialsProvider(credentialsProvider);
        }
        if (!defaultHeaders.isEmpty()) {
            httpClientBuilder.setDefaultHeaders(defaultHeaders);
        }
    }

    @SuppressWarnings("deprecation") // ClientTlsStrategyBuilder.build() is deprecated but no alternative in Apache HC5
    private static PoolingAsyncClientConnectionManager buildSslConnectionManager(OpenSearchNode node) {
        if (!node.isSslVerificationEnabled()) {
            try {
                SSLContext sslContext = SslUtils.createInsecureSslContext();
                return PoolingAsyncClientConnectionManagerBuilder.create()
                        .setTlsStrategy(ClientTlsStrategyBuilder.create()
                                .setSslContext(sslContext)
                                .setHostnameVerifier(NoopHostnameVerifier.INSTANCE)
                                .build())
                        .build();
            } catch (Exception e) {
                log.error("Failed to configure insecure SSL context, SSL verification will remain enabled", e);
                return null;
            }
        }

        if (node.getTruststorePath() != null && !node.getTruststorePath().isBlank()) {
            try {
                java.nio.file.Path path = java.nio.file.Path.of(node.getTruststorePath());
                char[] password = node.getTruststorePassword() != null
                        && !node.getTruststorePassword().isEmpty()
                        ? node.getTruststorePassword().toCharArray()
                        : null;
                SSLContext sslContext = SslUtils.createSslContext(path, password);
                return PoolingAsyncClientConnectionManagerBuilder.create()
                        .setTlsStrategy(ClientTlsStrategyBuilder.create()
                                .setSslContext(sslContext)
                                .build())
                        .build();
            } catch (Exception e) {
                throw new IllegalStateException("Failed to load truststore: " + node.getTruststorePath(), e);
            }
        }

        return null;
    }

    static long calculateDelay(int attempt, Duration maxRetryTimeout) {
        long maxDelay = maxRetryTimeout != null
                ? maxRetryTimeout.toMillis()
                : DEFAULT_MAX_RETRY_TIMEOUT_MS;
        return (long) Math.min(maxDelay, BASE_DELAY_MS * Math.pow(2, attempt));
    }

    static void sleepWithBackoff(int attempt, Duration maxRetryTimeout) {
        long delay = calculateDelay(attempt, maxRetryTimeout);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Sanitizes an OpenSearch index name by replacing forbidden characters and stripping
     * leading special characters.
     *
     * <p>OpenSearch index names cannot contain {@code \ / * ? " < > | } or spaces.
     * Additionally, index names cannot start with {@code -}, {@code +}, or {@code _}.
     *
     * @param name the raw index name to sanitize
     * @return sanitized index name safe for use in OpenSearch
     */
    public static String fixIndexName(String name) {
        String result = name.replaceAll("[\\\\/*?\"<>| ]", "_");
        return result.replaceFirst("^[-+_]*", "");
    }

    /**
     * Checks whether the given exception (or any exception in its cause chain) is a connection error.
     *
     * <p>Uses iterative traversal with depth limit to avoid {@link StackOverflowError}
     * in case of cyclic cause chains.
     *
     * @param ex the exception to check
     * @return true if a connection-related IOException is found in the cause chain
     */
    public static boolean isConnectionError(Throwable ex) {
        Throwable current = ex;
        int depth = 0;
        while (current != null && depth < 10) {
            if (current instanceof IOException) {
                return true;
            }
            Throwable cause = current.getCause();
            if (cause == current) {
                break;
            }
            current = cause;
            depth++;
        }
        return false;
    }

    /**
     * Holds a connected OpenSearch async client and its underlying transport.
     *
     * <p>Implements {@link AutoCloseable} to close the underlying transport.
     * The caller is responsible for closing this resource when done.
     */
    public record ConnectedClient(OpenSearchAsyncClient asyncClient,
                                  OpenSearchClient syncClient,
                                  OpenSearchTransport transport) implements AutoCloseable {

        @Override
        public void close() {
            if (transport != null) {
                try {
                    transport.close();
                } catch (IOException e) {
                    log.warn("Error closing OpenSearch transport", e);
                }
            }
        }
    }
}
