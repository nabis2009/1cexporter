package com.onec.log.exporter.alloy;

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
 * Utility class for Alloy OTLP HTTP authentication and client configuration.
 *
 * <p>Provides shared authentication logic for Alloy storage,
 * health indicators, and connection testing in the server module.
 *
 * <p>Supported authentication types:
 * <ul>
 *   <li>{@link AuthenticationType#NONE} -- no authentication</li>
 *   <li>{@link AuthenticationType#BASIC} -- HTTP Basic with username/password</li>
 *   <li>{@link AuthenticationType#BEARER} -- Bearer token authentication.
 *       A BEARER node without a token is rejected at construction, so the header is never
 *       silently omitted.</li>
 * </ul>
 */
public final class AlloyAuthUtils {

    private AlloyAuthUtils() {
    }

    /**
     * Adds an authentication header to the HTTP request builder based on the node configuration.
     *
     * @param builder the HTTP request builder to add the header to; must not be null
     * @param node the Alloy node with authentication settings; must not be null
     */
    public static void addAuthentication(HttpRequest.Builder builder, AlloyNode node) {
        com.onec.log.exporter.auth.AuthHeaderBuilder.apply(builder, node, node.getBearerToken(), "Alloy");
    }

    /**
     * Creates an {@link HttpClient} configured for the given Alloy node.
     *
     * @param node the Alloy node configuration (SSL settings); must not be null
     * @param connectTimeout the connection timeout for the HTTP client; must not be null
     * @param executor the executor for async operations; may be null
     * @return the configured HTTP client
     */
    public static HttpClient createHttpClient(AlloyNode node, Duration connectTimeout, Executor executor) {
        Objects.requireNonNull(node, "node must not be null");
        Objects.requireNonNull(connectTimeout, "connectTimeout must not be null");

        return HttpClientFactory.createHttpClient(node, connectTimeout, executor);
    }

    /**
     * Creates an {@link AlloyNode} from legacy single-URL configuration properties.
     *
     * <p>Determines the authentication type based on available credentials:
     * <ol>
     *   <li>If {@code bearerToken} is non-empty, uses {@link AuthenticationType#BEARER}</li>
     *   <li>If {@code username} is non-empty, uses {@link AuthenticationType#BASIC}</li>
     *   <li>Otherwise uses {@link AuthenticationType#NONE}</li>
     * </ol>
     *
     * @param url the Alloy endpoint URL; must not be null
     * @param username the username for basic auth; may be null
     * @param password the password for basic auth; may be null
     * @param bearerToken the bearer token; may be null
     * @return the configured AlloyNode
     */
    public static @NotNull AlloyNode createNodeFromLegacyConfig(
            @NotNull String url,
            @Nullable String username,
            @Nullable String password,
            @Nullable String bearerToken) {
        Objects.requireNonNull(url, "url must not be null");

        AlloyNode node = new AlloyNode();
        node.setHost(url);
        node.setUserName(username);
        node.setPassword(password);
        node.setBearerToken(bearerToken);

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
     * Resolves the list of Alloy nodes from configuration.
     *
     * <p>If explicit nodes are configured, they are returned as-is.
     * Otherwise, if a legacy single-URL is provided, a single node is created.
     *
     * @param nodes configured node list; may be null or empty
     * @param url legacy single URL; may be null or empty
     * @param username legacy username; may be null
     * @param password legacy password; may be null
     * @param bearerToken legacy bearer token; may be null
     * @return unmodifiable list of resolved nodes, possibly empty
     */
    public static @NotNull List<AlloyNode> resolveNodes(
            @Nullable List<AlloyNode> nodes,
            @Nullable String url,
            @Nullable String username,
            @Nullable String password,
            @Nullable String bearerToken) {

        if (nodes != null && !nodes.isEmpty()) {
            return Collections.unmodifiableList(new ArrayList<>(nodes));
        }

        if (url != null && !url.isBlank()) {
            AlloyNode node = createNodeFromLegacyConfig(url, username, password, bearerToken);
            return List.of(node);
        }

        return List.of();
    }
}
