package com.onec.log.exporter.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.onec.log.core.util.ReleasableResource;
import com.onec.log.core.util.SslUtils;
import com.onec.log.exporter.auth.AuthenticationType;
import org.apache.http.Header;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.message.BasicHeader;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Factory for creating and managing Elasticsearch client connections.
 *
 * <p>Encapsulates the connection logic (round-robin node selection, authentication,
 * ping verification, exponential backoff) used by {@link ElasticSearchStorage}
 * and {@link ElasticSearchEventLogQueryService}.
 *
 * <p>Also provides shared utility methods like {@link #fixIndexName(String)} for index name
 * sanitization across all Elasticsearch components.
 */
public final class ElasticSearchClientFactory {

    private static final Logger log = LoggerFactory.getLogger(ElasticSearchClientFactory.class);
    private static final int MIN_CONNECTION_ATTEMPTS = 10;
    private static final int NODE_RETRY_MULTIPLIER = 3;
    private static final long DEFAULT_MAX_RETRY_TIMEOUT_MS = 30_000L;
    private static final long BASE_DELAY_MS = 1000;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private ElasticSearchClientFactory() {
    }

    /**
     * Attempts to connect to one of the provided Elasticsearch nodes using round-robin selection.
     *
     * @param nodes           list of nodes to connect to
     * @param maxRetryTimeout maximum timeout for connection attempts
     * @param nodeCounter     shared atomic counter for round-robin node selection
     * @param logPrefix       prefix for log messages to distinguish callers
     * @return a connected {@link ConnectedClient} containing both the async client and low-level client
     * @throws ElasticSearchStorageException if connection to all nodes fails
     */
    public static ConnectedClient connect(List<ElasticSearchNode> nodes,
                                          Duration maxRetryTimeout,
                                          AtomicInteger nodeCounter,
                                          String logPrefix) {
        int attempts = 0;
        int maxAttempts = Math.max(MIN_CONNECTION_ATTEMPTS, nodes.size() * NODE_RETRY_MULTIPLIER);

        while (attempts < maxAttempts) {
            if (Thread.currentThread().isInterrupted()) {
                throw new ElasticSearchStorageException(logPrefix + ": connection interrupted");
            }

            ConnectedClient result = tryConnectToNode(nodes, maxRetryTimeout, nodeCounter, logPrefix);
            if (result != null) {
                return result;
            }

            attempts++;
            if (attempts < maxAttempts) {
                sleepWithBackoff(attempts - 1, maxRetryTimeout);
            }
        }

        throw new ElasticSearchStorageException(
                "Failed to connect to any of " + nodes.size() + " ElasticSearch nodes (" + logPrefix + ")");
    }

    private static ConnectedClient tryConnectToNode(List<ElasticSearchNode> nodes,
                                                    Duration maxRetryTimeout,
                                                    AtomicInteger nodeCounter,
                                                    String logPrefix) {
        int index = (nodeCounter.getAndIncrement() & 0x7FFFFFFF) % nodes.size();
        ElasticSearchNode candidateNode = nodes.get(index);

        String hostUrl = candidateNode.getHost();
        log.info("{} trying to connect to {}", logPrefix, hostUrl);

        HttpHost httpHost = HttpHost.create(hostUrl);
        RestClientBuilder builder = RestClient.builder(httpHost);

        configureConnectionSecurity(builder, candidateNode);

        try (var clientHolder = new ReleasableResource<>(builder.build())) {
            RestClient localLowLevelClient = clientHolder.get();
            var jsonpMapper = new JacksonJsonpMapper(MAPPER);
            var transport = new RestClientTransport(localLowLevelClient, jsonpMapper);
            var localClient = new ElasticsearchAsyncClient(transport);

            boolean isAlive = localClient.ping()
                    .get(maxRetryTimeout.getSeconds(), TimeUnit.SECONDS)
                    .value();

            if (isAlive) {
                log.info("{} successfully connected to {}", logPrefix, hostUrl);
                return new ConnectedClient(localClient, clientHolder.release());
            } else {
                log.warn("Ping failed for {}", hostUrl);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Connection interrupted for {}: {}", hostUrl, e.getMessage());
        } catch (Exception e) {
            log.warn("Failed to connect to {}: {}", hostUrl, e.getMessage());
        }

        return null;
    }

    /**
     * Configures authentication and SSL settings on the given {@link RestClientBuilder}
     * based on the provided {@link ElasticSearchNode} configuration.
     *
     * <p>Supports BASIC, API_KEY, and NONE authentication types.
     * When {@link ElasticSearchNode#isSslVerificationEnabled()} is false, SSL certificate
     * verification is disabled (insecure, for development/testing only).
     *
     * @param builder the RestClientBuilder to configure
     * @param node    the node configuration containing auth and SSL settings
     */
    public static void configureConnectionSecurity(RestClientBuilder builder, ElasticSearchNode node) {
        BasicCredentialsProvider credentialsProvider = null;
        boolean disableSslVerification = !node.isSslVerificationEnabled();
        AuthenticationType authType = node.getAuthenticationType() != null
                ? node.getAuthenticationType() : AuthenticationType.NONE;

        if (authType == AuthenticationType.BASIC) {
            credentialsProvider = new BasicCredentialsProvider();
            credentialsProvider.setCredentials(AuthScope.ANY,
                    new UsernamePasswordCredentials(node.getUserName(), node.getPassword()));
        } else if (authType == AuthenticationType.API_KEY) {
            configureApiKeyAuth(builder, node);
        }

        boolean hasTruststore = node.getTruststorePath() != null && !node.getTruststorePath().isBlank();
        if (credentialsProvider != null || disableSslVerification || hasTruststore) {
            final BasicCredentialsProvider finalCredentials = credentialsProvider;
            builder.setHttpClientConfigCallback(httpClientBuilder -> {
                configureSslContext(httpClientBuilder, node, disableSslVerification);
                if (finalCredentials != null) {
                    httpClientBuilder.setDefaultCredentialsProvider(finalCredentials);
                }
                return httpClientBuilder;
            });
        }
    }

    private static void configureApiKeyAuth(RestClientBuilder builder, ElasticSearchNode node) {
        if (node.getId() == null || node.getApiKey() == null) {
            throw new IllegalArgumentException(
                    "API_KEY authentication requires non-null id and apiKey");
        }
        String apiKeyAuth = "ApiKey " + Base64.getEncoder().encodeToString(
                (node.getId() + ":" + node.getApiKey()).getBytes(StandardCharsets.UTF_8));
        Header[] defaultHeaders = {new BasicHeader("Authorization", apiKeyAuth)};
        builder.setDefaultHeaders(defaultHeaders);
    }

    private static void configureSslContext(
            org.apache.http.impl.nio.client.HttpAsyncClientBuilder httpClientBuilder,
            ElasticSearchNode node,
            boolean disableSslVerification) {
        if (disableSslVerification) {
            try {
                SSLContext sslContext = SslUtils.createInsecureSslContext();
                httpClientBuilder.setSSLContext(sslContext);
                httpClientBuilder.setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to configure insecure SSL context", e);
            }
        } else if (node.getTruststorePath() != null && !node.getTruststorePath().isBlank()) {
            try {
                java.nio.file.Path path = java.nio.file.Path.of(node.getTruststorePath());
                char[] password = node.getTruststorePassword() != null
                        && !node.getTruststorePassword().isEmpty()
                        ? node.getTruststorePassword().toCharArray()
                        : null;
                SSLContext sslContext = SslUtils.createSslContext(path, password);
                httpClientBuilder.setSSLContext(sslContext);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to load truststore: " + node.getTruststorePath(), e);
            }
        }
    }

    private static void sleepWithBackoff(int attempt, Duration maxRetryTimeout) {
        long maxDelay = maxRetryTimeout != null
                ? maxRetryTimeout.toMillis()
                : DEFAULT_MAX_RETRY_TIMEOUT_MS;

        long delay = (long) Math.min(maxDelay, BASE_DELAY_MS * Math.pow(2, attempt));

        try {
            Thread.sleep(delay);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Sanitizes an Elasticsearch index name by replacing forbidden characters and stripping
     * leading special characters.
     *
     * <p>Elasticsearch index names cannot contain {@code \ / * ? " < > | } or spaces.
     * Additionally, index names cannot start with {@code -}, {@code +}, or {@code _}.
     *
     * @param name the raw index name to sanitize
     * @return sanitized index name safe for use in Elasticsearch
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
     * Holds a connected Elasticsearch async client and its underlying low-level REST client.
     *
     * <p>Implements {@link Closeable} to close the underlying REST client.
     * The caller is responsible for closing this resource when done.
     */
    public record ConnectedClient(ElasticsearchAsyncClient asyncClient, RestClient restClient) implements Closeable {

        @Override
        public void close() throws IOException {
            if (restClient != null) {
                restClient.close();
            }
        }
    }
}
