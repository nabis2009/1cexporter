package com.onec.log.exporter.opensearch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.onec.log.core.util.CredentialMasker;
import com.onec.log.core.util.ReleasableResource;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.connection.ConnectionManager;
import com.onec.log.core.util.SslUtils;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.exporter.util.StorageSslUtils;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.core5.function.Callback;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.message.BasicHeader;
import org.jetbrains.annotations.Nullable;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.nio.channels.ClosedSelectorException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Factory for creating and managing OpenSearch client connections.
 *
 * <p>Encapsulates the connection logic (round-robin node selection, authentication,
 * ping verification) used by {@link OpenSearchStorage} and {@link OpenSearchEventLogQueryService}:
 * one connection attempt, a single pass over the nodes; retrying it is up to the caller (GitLab #122).
 *
 * <p>Also provides shared utility methods like {@link #fixIndexName(String)} for index name
 * sanitization across all OpenSearch components.
 */
public final class OpenSearchClientFactory {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchClientFactory.class);
    /** The logger the HTTP client's default IO reactor exception callback writes to. */
    private static final Logger REACTOR_LOG = LoggerFactory.getLogger("org.apache.hc.client5.http.impl.async");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private OpenSearchClientFactory() {
    }

    /**
     * Makes one connection attempt: a single pass over the nodes, each node once, starting from the one
     * after the node tried last, with no pauses (GitLab #122). Retrying a failed attempt is up to the caller:
     * a storage's write, the spill replay, the exporters manager, the next query.
     *
     * @param nodes       list of nodes to connect to
     * @param nodeCounter shared atomic counter for round-robin node selection
     * @param logPrefix   prefix for log messages to distinguish callers
     * @return a connected {@link ConnectedClient} containing async client and transport
     * @throws OpenSearchStorageException if no node answers
     */
    public static ConnectedClient connect(List<OpenSearchNode> nodes,
                                          AtomicInteger nodeCounter,
                                          String logPrefix) {
        for (int tried = 0; tried < nodes.size(); tried++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new OpenSearchStorageException(logPrefix + ": connection interrupted");
            }

            ConnectedClient result = tryConnectToNode(nodes, nodeCounter, logPrefix);
            if (result != null) {
                return result;
            }
        }

        throw new OpenSearchStorageException(
                "Failed to connect to any of " + nodes.size() + " OpenSearch nodes (" + logPrefix + ")");
    }

    /**
     * Makes one connection attempt, like {@link #connect(List, AtomicInteger, String)}.
     *
     * @param maxRetryTimeout ignored
     * @deprecated since 2.9.0, scheduled for removal in 3.0. {@code maxRetryTimeout} only paced the
     * connection loop, which is gone (GitLab #122). Use {@link #connect(List, AtomicInteger, String)}.
     */
    @Deprecated(since = "2.9.0", forRemoval = true)
    public static ConnectedClient connect(List<OpenSearchNode> nodes,
                                          Duration maxRetryTimeout,
                                          AtomicInteger nodeCounter,
                                          String logPrefix) {
        return connect(nodes, nodeCounter, logPrefix);
    }

    private static ConnectedClient tryConnectToNode(List<OpenSearchNode> nodes,
                                                    AtomicInteger nodeCounter,
                                                    String logPrefix) {
        int index = (nodeCounter.getAndIncrement() & 0x7FFFFFFF) % nodes.size();
        OpenSearchNode candidateNode = nodes.get(index);

        String hostUrl = candidateNode.getHost();
        String loggedHost = CredentialMasker.mask(hostUrl);
        log.info("{} trying to connect to {}", logPrefix, loggedHost);

        try {
            HttpHost httpHost = HttpHost.create(hostUrl);
            ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder
                    .builder(httpHost)
                    .setMapper(new JacksonJsonpMapper(MAPPER));

            configureHttpClient(builder, candidateNode, OpenSearchClientFactory::logReactorException);

            try (var transportHolder = new ReleasableResource<>(builder.build())) {
                OpenSearchTransport localTransport = transportHolder.get();
                OpenSearchClient localSyncClient = new OpenSearchClient(localTransport);
                OpenSearchAsyncClient localAsyncClient = new OpenSearchAsyncClient(localTransport);

                boolean isAlive = ping(localSyncClient);
                if (isAlive) {
                    log.info("{} successfully connected to {}", logPrefix, loggedHost);
                    return new ConnectedClient(localAsyncClient, localSyncClient, transportHolder.release());
                } else {
                    log.warn("Ping failed for {}", loggedHost);
                }
            }
        } catch (Exception e) {
            ConnectionManager.logFailedConnectAttempt(log, loggedHost, e);
        }

        return null;
    }

    /**
     * Pings the node, restoring the interrupt status before the transport is closed.
     *
     * <p>The sync ping waits on a future, and an interrupt ends that wait with an {@code InterruptedException},
     * which clears the status; the transport rethrows it wrapped in a {@code RuntimeException}. Restoring the
     * status in the {@code catch} of {@link #tryConnectToNode} would be too late: by then try-with-resources
     * has already closed the transport, and its graceful IO reactor shutdown waits for the request still in
     * flight — against a node that accepts connections but does not answer, longer than closing the storage
     * may wait for the connection attempt (GitLab #114). With the status restored first, the transport skips
     * that wait and closes the IO reactor at once (see {@link #logReactorException}).
     */
    private static boolean ping(OpenSearchClient client) throws IOException {
        try {
            return client.ping().value();
        } catch (RuntimeException e) {
            if (e.getCause() instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw e;
        }
    }

    /**
     * IO reactor exception callback of the clients this factory creates: logs like the client's default
     * callback, except a closed selector.
     *
     * <p>A connection attempt that closing the storage cut short (GitLab #114) closes its transport from an
     * interrupted thread. The client then skips the graceful shutdown and closes the IO reactor at once,
     * selector included, while the reactor's own thread is still running. That thread fails to walk the
     * selector's channels with {@link ClosedSelectorException}, which the default callback logs at ERROR
     * with a stack trace. Nothing is left open: the immediate shutdown has already closed every channel.
     * A connected client whose graceful shutdown runs out of time ends the same way.
     */
    private static void logReactorException(Exception e) {
        if (e instanceof ClosedSelectorException) {
            log.debug("I/O reactor stopped after an immediate shutdown: {}", e.toString());
        } else {
            REACTOR_LOG.error(e.getMessage(), e);
        }
    }

    public static void configureAuthentication(ApacheHttpClient5TransportBuilder builder, OpenSearchNode node) {
        configureHttpClient(builder, node, null);
    }

    private static void configureHttpClient(ApacheHttpClient5TransportBuilder builder,
                                            OpenSearchNode node,
                                            @Nullable Callback<Exception> reactorExceptionCallback) {
        PoolingAsyncClientConnectionManager connectionManager = buildSslConnectionManager(node);
        try {
            BasicCredentialsProvider credentialsProvider = buildCredentialsProvider(node);
            List<BasicHeader> defaultHeaders = buildApiKeyHeaders(node);

            if (connectionManager != null || credentialsProvider != null || !defaultHeaders.isEmpty()
                    || reactorExceptionCallback != null) {
                builder.setHttpClientConfigCallback(httpClientBuilder -> {
                    applyHttpClientConfig(httpClientBuilder, connectionManager, credentialsProvider, defaultHeaders);
                    if (reactorExceptionCallback != null) {
                        httpClientBuilder.setIoReactorExceptionCallback(reactorExceptionCallback);
                    }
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

        if (StorageSslUtils.hasTruststore(node)) {
            SSLContext sslContext = StorageSslUtils.loadTruststore(node);
            return PoolingAsyncClientConnectionManagerBuilder.create()
                    .setTlsStrategy(ClientTlsStrategyBuilder.create()
                            .setSslContext(sslContext)
                            .build())
                    .build();
        }

        return null;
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
     * <p>Walks the chain through {@link ExceptionUtils#causeChain}, which ends on a cyclic chain.
     *
     * @param ex the exception to check
     * @return true if a connection-related IOException is found in the cause chain
     */
    public static boolean isConnectionError(Throwable ex) {
        return ExceptionUtils.findCause(ex, IOException.class) != null;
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
