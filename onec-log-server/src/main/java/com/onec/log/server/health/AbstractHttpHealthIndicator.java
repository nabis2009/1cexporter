package com.onec.log.server.health;

import com.onec.log.core.util.UrlUtils;
import com.onec.log.exporter.auth.AbstractStorageNode;
import com.onec.log.starter.OnecLogProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Base health indicator for HTTP-based storage backends (Loki, Alloy, Logstash).
 *
 * <p>Checks availability by sending {@code GET} to the configured health endpoint
 * of the active node. Supports multi-node failover: during initialization,
 * each configured node is probed and the first responsive node becomes
 * the active node for subsequent health checks.
 *
 * <p>Subclasses define the storage-specific behavior via template methods:
 * node resolution, authentication, health check URI, and HTTP client creation.
 *
 * @param <TNode> the concrete node type extending {@link AbstractStorageNode}
 */
@SuppressWarnings("java:S119") // TNode — проектное соглашение для type parameters
abstract class AbstractHttpHealthIndicator<TNode extends AbstractStorageNode> implements HealthIndicator {

    private static final int HTTP_SERVER_ERROR = 500;
    private static final String DETAIL_ERROR = "error";
    private static final String DETAIL_MESSAGE = "message";
    private static final String DETAIL_ACTIVE_NODE = "activeNode";

    protected final Logger log = LoggerFactory.getLogger(getClass());
    protected final OnecLogProperties properties;
    private final ExecutorService executor;
    /**
     * Бюджет одиночной проверки уже подключённой ноды. Перебор нод при инициализации использует не
     * его, а долю от него — см. {@code attemptBudget}.
     */
    private final Duration healthCheckTimeout;
    private HttpClient httpClient;
    private String activeNodeHost;

    protected AbstractHttpHealthIndicator(OnecLogProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.healthCheckTimeout = Duration.ofSeconds(properties.getServer().getHealthCheckTimeoutSec());
        initializeClient();
    }

    /**
     * Returns the human-readable storage name for log messages (e.g. "Loki", "Alloy", "Logstash").
     */
    protected abstract String storageName();

    /**
     * Checks whether the storage backend is enabled in the configuration.
     */
    protected abstract boolean isStorageEnabled();

    /**
     * Resolves the list of nodes from the current configuration.
     *
     * @return list of resolved nodes, possibly empty
     */
    protected abstract List<TNode> resolveNodes();

    /**
     * Creates an {@link HttpClient} configured for the given node.
     *
     * @param node           the storage node configuration
     * @param connectTimeout the connection timeout
     * @param executor       the executor for async operations
     * @return the configured HTTP client
     */
    protected abstract HttpClient createNodeHttpClient(TNode node, Duration connectTimeout, ExecutorService executor);

    /**
     * Adds authentication headers to the HTTP request builder for the given node.
     *
     * @param requestBuilder the request builder to configure
     * @param node           the storage node with authentication settings
     */
    protected abstract void addAuthentication(HttpRequest.Builder requestBuilder, TNode node);

    /**
     * Builds the health check URI for the given host.
     *
     * @param host the node host URL
     * @return the URI for the health check endpoint
     */
    protected abstract URI buildHealthCheckUri(String host);

    /**
     * Adds extra headers (beyond authentication) to the health check request.
     *
     * <p>Default implementation is a no-op. Override in subclasses
     * that require additional headers (e.g. tenant headers for Loki).
     *
     * @param requestBuilder the request builder to configure
     * @param node           the storage node
     */
    protected void addExtraHeaders(HttpRequest.Builder requestBuilder, TNode node) {
        // no-op by default
    }

    private synchronized void initializeClient() {
        if (!isStorageEnabled()) {
            return;
        }

        List<TNode> nodes = resolveNodes();
        if (nodes.isEmpty()) {
            if (log.isWarnEnabled()) {
                log.warn("{} is enabled but no nodes configured", storageName());
            }
            return;
        }

        // Бюджет цикла делится на ноды. Раньше каждой доставался весь бюджет, поэтому первая же
        // нода, упавшая по таймауту, не оставляла времени остальным и результатом всегда был
        // DOWN(timeout), а не содержательная причина.
        Duration perNodeTimeout = HealthCheckBudget.perAttempt(
                healthCheckTimeout.toSeconds(), nodes.size());

        for (TNode node : nodes) {
            // Stop probing if the thread was interrupted (e.g. during shutdown): no node was
            // connected, so leave httpClient/activeNodeHost null and let health() report DOWN.
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            if (tryConnectNode(node, perNodeTimeout)) {
                return;
            }
        }
    }

    private boolean tryConnectNode(TNode node, Duration perNodeTimeout) {
        try {
            HttpClient client = createNodeHttpClient(node, perNodeTimeout, executor);
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(buildHealthCheckUri(node.getHost()))
                    .timeout(perNodeTimeout)
                    .GET();

            addAuthentication(requestBuilder, node);
            addExtraHeaders(requestBuilder, node);

            HttpResponse<String> response = client.send(
                    requestBuilder.build(),
                    HttpResponse.BodyHandlers.ofString()
            );

            if (response.statusCode() < HTTP_SERVER_ERROR) {
                closeClient();
                this.httpClient = client;
                this.activeNodeHost = node.getHost();
                if (log.isInfoEnabled()) {
                    log.info("{} health indicator initialized with node: {}", storageName(), node.getHost());
                }
                return true;
            }
            client.close();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            if (log.isWarnEnabled()) {
                log.warn("{} health indicator initialization interrupted", storageName());
            }
            // Not connected: httpClient/activeNodeHost were never set. Returning false (not true)
            // keeps the state honest — the preserved interrupt flag stops the caller's node loop.
            return false;
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("Failed to connect to {} node {}: {}", storageName(), node.getHost(),
                        sanitizeMessage(e.getMessage()));
            }
        }
        return false;
    }

    @Override
    public synchronized Health health() {
        if (!isStorageEnabled()) {
            return Health.unknown()
                    .withDetail(DETAIL_MESSAGE, storageName() + " storage is not enabled")
                    .build();
        }

        if (httpClient == null) {
            initializeClient();
        }

        if (httpClient == null || activeNodeHost == null) {
            return Health.down()
                    .withDetail(DETAIL_ERROR, "No available " + storageName() + " nodes")
                    .build();
        }

        List<TNode> nodes = resolveNodes();
        TNode activeNode = nodes.stream()
                .filter(n -> n.getHost().equals(activeNodeHost))
                .findFirst()
                .orElse(null);

        if (activeNode == null) {
            return Health.down()
                    .withDetail(DETAIL_ERROR, "Active node configuration not found")
                    .build();
        }

        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(buildHealthCheckUri(activeNodeHost))
                    .timeout(healthCheckTimeout)
                    .GET();

            addAuthentication(requestBuilder, activeNode);
            addExtraHeaders(requestBuilder, activeNode);

            long start = System.nanoTime();
            HttpResponse<String> response = httpClient.send(
                    requestBuilder.build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            if (response.statusCode() < HTTP_SERVER_ERROR) {
                return Health.up()
                        .withDetail(DETAIL_ACTIVE_NODE, activeNodeHost)
                        .withDetail("pingMs", pingMs)
                        .build();
            } else {
                return Health.down()
                        .withDetail(DETAIL_ERROR, "HTTP " + response.statusCode())
                        .withDetail(DETAIL_ACTIVE_NODE, activeNodeHost)
                        .withDetail("pingMs", pingMs)
                        .build();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("{} health check interrupted: {}", storageName(), sanitizeMessage(e.getMessage()));
            closeClient();
            return Health.down()
                    .withDetail(DETAIL_ERROR, e.getClass().getSimpleName())
                    .withDetail(DETAIL_MESSAGE, sanitizeMessage(e.getMessage()))
                    .build();
        } catch (Exception e) {
            log.warn("{} health check failed: {}", storageName(), sanitizeMessage(e.getMessage()));
            closeClient();
            return Health.down()
                    .withDetail(DETAIL_ERROR, e.getClass().getSimpleName())
                    .withDetail(DETAIL_MESSAGE, sanitizeMessage(e.getMessage()))
                    .build();
        }
    }

    /**
     * Готовит текст ошибки к публикации и к записи в лог.
     *
     * <p>HTTP-бэкенды (Loki, Alloy, VictoriaLogs) отдавали {@code e.getMessage()} и в
     * health-детали, и в WARN без всякой обработки, хотя сообщение клиента может содержать URL с
     * userinfo. Точек утечки было две — деталь и лог, — поэтому маскирование применяется в обеих.
     */
    private String sanitizeMessage(String message) {
        return HealthMessages.sanitize(message);
    }

    @PreDestroy
    public synchronized void cleanup() {
        if (log.isInfoEnabled()) {
            log.info("Closing {} health indicator", storageName());
        }
        closeClient();
        executor.shutdown();
        try {
            int forceTimeout = properties.getShutdown().getForceTimeoutSec();
            if (!executor.awaitTermination(forceTimeout, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException _) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void closeClient() {
        if (this.httpClient != null) {
            this.httpClient.close();
        }
        this.httpClient = null;
        this.activeNodeHost = null;
    }

    /**
     * Strips trailing slashes from the host URL and appends the given path suffix.
     *
     * @param host       the node host URL
     * @param pathSuffix the path to append (e.g. "/ready", "/-/ready")
     * @return the constructed URI
     */
    protected static URI buildUri(String host, String pathSuffix) {
        return URI.create(UrlUtils.join(host, pathSuffix));
    }
}
