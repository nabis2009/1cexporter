package com.onec.log.exporter.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.onec.log.core.util.CredentialMasker;
import com.onec.log.core.util.ReleasableResource;
import com.onec.log.core.util.SslUtils;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.connection.ConnectionManager;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.exporter.util.StorageSslUtils;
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
 * ping verification) used by {@link ElasticSearchStorage} and {@link ElasticSearchEventLogQueryService}:
 * one connection attempt, a single pass over the nodes; retrying it is up to the caller (GitLab #122).
 *
 * <p>Also provides shared utility methods like {@link #fixIndexName(String)} for index name
 * sanitization across all Elasticsearch components.
 */
public final class ElasticSearchClientFactory {

    private static final Logger log = LoggerFactory.getLogger(ElasticSearchClientFactory.class);

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private ElasticSearchClientFactory() {
    }

    /**
     * Makes one connection attempt: a single pass over the nodes, each node once, starting from the one
     * after the node tried last, with no pauses (GitLab #122). Retrying a failed attempt is up to the caller:
     * a storage's write, the spill replay, the exporters manager, the next query.
     *
     * @param nodes           list of nodes to connect to
     * @param maxRetryTimeout how long the ping of one node may take
     * @param nodeCounter     shared atomic counter for round-robin node selection
     * @param logPrefix       prefix for log messages to distinguish callers
     * @return a connected {@link ConnectedClient} containing both the async client and low-level client
     * @throws ElasticSearchStorageException if no node answers
     */
    public static ConnectedClient connect(List<ElasticSearchNode> nodes,
                                          Duration maxRetryTimeout,
                                          AtomicInteger nodeCounter,
                                          String logPrefix) {
        for (int tried = 0; tried < nodes.size(); tried++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new ElasticSearchStorageException(logPrefix + ": connection interrupted");
            }

            ConnectedClient result = tryConnectToNode(nodes, maxRetryTimeout, nodeCounter, logPrefix);
            if (result != null) {
                return result;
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
        String loggedHost = CredentialMasker.mask(hostUrl);
        log.info("{} trying to connect to {}", logPrefix, loggedHost);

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
                log.info("{} successfully connected to {}", logPrefix, loggedHost);
                return new ConnectedClient(localClient, clientHolder.release());
            } else {
                log.warn("Ping failed for {}", loggedHost);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ConnectionManager.logFailedConnectAttempt(log, loggedHost, e);
        } catch (Exception e) {
            ConnectionManager.logFailedConnectAttempt(log, loggedHost, e);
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

        boolean hasTruststore = StorageSslUtils.hasTruststore(node);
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
        } else if (StorageSslUtils.hasTruststore(node)) {
            httpClientBuilder.setSSLContext(StorageSslUtils.loadTruststore(node));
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
     * <p>Walks the chain through {@link ExceptionUtils#causeChain}, which ends on a cyclic chain.
     *
     * @param ex the exception to check
     * @return true if a connection-related IOException is found in the cause chain
     */
    public static boolean isConnectionError(Throwable ex) {
        return ExceptionUtils.findCause(ex, IOException.class) != null;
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
