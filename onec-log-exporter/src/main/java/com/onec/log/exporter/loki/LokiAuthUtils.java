package com.onec.log.exporter.loki;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.util.HttpClientFactory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Utility class for Loki Push API authentication and client configuration.
 *
 * <p>Provides shared authentication logic for Loki storage,
 * health indicators, and connection testing in the server module.
 *
 * <p>Supported authentication types:
 * <ul>
 *   <li>{@link AuthenticationType#NONE} -- no authentication</li>
 *   <li>{@link AuthenticationType#BASIC} -- HTTP Basic with username/password</li>
 *   <li>{@link AuthenticationType#BEARER} -- Bearer token authentication
 *       (standard for Grafana Cloud Loki).
 *       A BEARER node without a token is rejected at construction, so the header is never
 *       silently omitted
 *       (defensive behavior to avoid sending malformed headers).</li>
 * </ul>
 */
public final class LokiAuthUtils {

    private static final String NODE_NOT_NULL = "node must not be null";
    private static final String BUILDER_NOT_NULL = "builder must not be null";

    private LokiAuthUtils() {
    }

    /**
     * Adds an authentication header to the HTTP request builder based on the node configuration.
     *
     * <p>For {@link AuthenticationType#BASIC}, encodes {@code username:password} as Base64
     * and sets the {@code Authorization: Basic ...} header. Null username or password is treated
     * as an empty string.
     *
     * <p>For {@link AuthenticationType#BEARER}, sets the {@code Authorization: Bearer <token>}
     * header. If bearerToken is null or empty, the header is <strong>not</strong> added
     * and the misconfiguration is reported at construction, not per request.
     *
     * @param builder the HTTP request builder to add the header to; must not be null
     * @param node the Loki node with authentication settings; must not be null
     * @throws NullPointerException if builder or node is null
     */
    public static void addAuthentication(HttpRequest.Builder builder, LokiNode node) {
        com.onec.log.exporter.auth.AuthHeaderBuilder.apply(builder, node, node.getBearerToken(), "Loki");
    }

    /**
     * Adds the {@code X-Scope-OrgID} header for multi-tenant Loki.
     *
     * <p>Node-level tenantId takes priority over the global tenantId.
     * If neither is set, the header is not added.
     * This header is required for Grafana Cloud and multi-tenant self-hosted Loki deployments.
     *
     * @param builder the HTTP request builder to add the header to; must not be null
     * @param node the Loki node with tenant configuration; must not be null
     * @param globalTenantId fallback tenant ID from storage settings; may be null
     * @throws NullPointerException if builder or node is null
     */
    public static void addTenantHeader(HttpRequest.Builder builder, LokiNode node, String globalTenantId) {
        Objects.requireNonNull(builder, BUILDER_NOT_NULL);
        Objects.requireNonNull(node, NODE_NOT_NULL);

        String tenantId = node.getTenantId();
        if (tenantId == null || tenantId.isEmpty()) {
            tenantId = globalTenantId;
        }
        if (tenantId != null && !tenantId.isEmpty()) {
            builder.header("X-Scope-OrgID", tenantId);
        }
    }

    /**
     * Creates an {@link HttpClient} configured for the given Loki node.
     *
     * <p>When {@link LokiNode#isSslVerificationEnabled()} returns {@code false},
     * an insecure {@link javax.net.ssl.SSLContext SSLContext} that trusts all certificates is applied.
     * If creating the insecure context fails (extremely unlikely at runtime),
     * a warning is logged and the client is built with the JVM default SSL context.
     *
     * @param node the Loki node configuration (SSL settings); must not be null
     * @param connectTimeout the connection timeout for the HTTP client; must not be null
     * @param executor the executor for async operations; may be null (client uses its default)
     * @return the configured HTTP client
     * @throws NullPointerException if node or connectTimeout is null
     */
    public static HttpClient createHttpClient(LokiNode node, Duration connectTimeout, Executor executor) {
        Objects.requireNonNull(node, NODE_NOT_NULL);
        Objects.requireNonNull(connectTimeout, "connectTimeout must not be null");

        return HttpClientFactory.createHttpClient(node, connectTimeout, executor);
    }

    /**
     * Creates a {@link LokiNode} from legacy single-URL configuration properties.
     *
     * <p>Determines the authentication type based on available credentials:
     * <ol>
     *   <li>If {@code bearerToken} is non-empty, uses {@link AuthenticationType#BEARER}</li>
     *   <li>If {@code username} is non-empty, uses {@link AuthenticationType#BASIC}</li>
     *   <li>Otherwise uses {@link AuthenticationType#NONE}</li>
     * </ol>
     *
     * @param url the Loki endpoint URL; must not be null
     * @param username the username for basic auth; may be null
     * @param password the password for basic auth; may be null
     * @param bearerToken the bearer token; may be null
     * @param tenantId the tenant ID for multi-tenant Loki; may be null
     * @return the configured LokiNode
     * @throws NullPointerException if url is null
     */
    public static @NotNull LokiNode createNodeFromLegacyConfig(
            @NotNull String url,
            @Nullable String username,
            @Nullable String password,
            @Nullable String bearerToken,
            @Nullable String tenantId) {
        Objects.requireNonNull(url, "url must not be null");

        LokiNode node = new LokiNode();
        node.setHost(url);
        node.setUserName(username);
        node.setPassword(password);
        node.setBearerToken(bearerToken);

        if (tenantId != null && !tenantId.isEmpty()) {
            node.setTenantId(tenantId);
        }

        // isBlank, not isEmpty: inferring BEARER from a whitespace-only token would build a node
        // that the storage then rejects at construction — and before that check existed, one that
        // sent a meaningless Authorization header on every request.
        if (bearerToken != null && !bearerToken.isBlank()) {
            node.setAuthenticationType(AuthenticationType.BEARER);
        } else if (username != null && !username.isEmpty()) {
            node.setAuthenticationType(AuthenticationType.BASIC);
        } else {
            node.setAuthenticationType(AuthenticationType.NONE);
        }

        return node;
    }

    /**
     * Resolves the list of Loki nodes from configuration.
     *
     * <p>If explicit nodes are configured, they are returned as-is.
     * Otherwise, if a legacy single-URL is provided, a single node is created
     * using {@link #createNodeFromLegacyConfig}.
     *
     * @param nodes configured node list; may be null or empty
     * @param url legacy single URL; may be null or empty
     * @param username legacy username; may be null
     * @param password legacy password; may be null
     * @param bearerToken legacy bearer token; may be null
     * @param tenantId tenant ID; may be null
     * @return unmodifiable list of resolved nodes, possibly empty
     */
    public static @NotNull List<LokiNode> resolveNodes(
            @Nullable List<LokiNode> nodes,
            @Nullable String url,
            @Nullable String username,
            @Nullable String password,
            @Nullable String bearerToken,
            @Nullable String tenantId) {

        if (nodes != null && !nodes.isEmpty()) {
            return Collections.unmodifiableList(new ArrayList<>(nodes));
        }

        if (url != null && !url.isBlank()) {
            LokiNode node = createNodeFromLegacyConfig(url, username, password, bearerToken, tenantId);
            return List.of(node);
        }

        return List.of();
    }
}
