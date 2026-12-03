package com.onec.log.exporter.victorialogs;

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
 * Utility class for VictoriaLogs authentication and client configuration.
 *
 * <p>Supported authentication types:
 * <ul>
 *   <li>{@link AuthenticationType#NONE} -- no authentication</li>
 *   <li>{@link AuthenticationType#BASIC} -- HTTP Basic with username/password</li>
 *   <li>{@link AuthenticationType#BEARER} -- Bearer token authentication</li>
 * </ul>
 */
public final class VictoriaLogsAuthUtils {

    private static final String NODE_NOT_NULL = "node must not be null";
    private static final String BUILDER_NOT_NULL = "builder must not be null";

    private VictoriaLogsAuthUtils() {
    }

    /**
     * Adds an authentication header to the HTTP request builder based on the node configuration.
     */
    public static void addAuthentication(HttpRequest.Builder builder, VictoriaLogsNode node) {
        com.onec.log.exporter.auth.AuthHeaderBuilder.apply(builder, node, node.getBearerToken(), "VictoriaLogs");
    }

    /**
     * Adds multi-tenancy headers (AccountID, ProjectID) for VictoriaLogs.
     *
     * <p>Node-level values take priority over global values.
     */
    public static void addTenantHeaders(HttpRequest.Builder builder, VictoriaLogsNode node,
                                        String globalAccountId, String globalProjectId) {
        Objects.requireNonNull(builder, BUILDER_NOT_NULL);
        Objects.requireNonNull(node, NODE_NOT_NULL);

        String accountId = node.getAccountId();
        if (accountId == null || accountId.isEmpty()) {
            accountId = globalAccountId;
        }
        if (accountId != null && !accountId.isEmpty()) {
            builder.header("AccountID", accountId);
        }

        String projectId = node.getProjectId();
        if (projectId == null || projectId.isEmpty()) {
            projectId = globalProjectId;
        }
        if (projectId != null && !projectId.isEmpty()) {
            builder.header("ProjectID", projectId);
        }
    }

    /**
     * Creates an {@link HttpClient} configured for the given VictoriaLogs node.
     */
    public static HttpClient createHttpClient(VictoriaLogsNode node, Duration connectTimeout, Executor executor) {
        Objects.requireNonNull(node, NODE_NOT_NULL);
        Objects.requireNonNull(connectTimeout, "connectTimeout must not be null");

        return HttpClientFactory.createHttpClient(node, connectTimeout, executor);
    }

    /**
     * Creates a {@link VictoriaLogsNode} from legacy single-URL configuration properties.
     */
    public static @NotNull VictoriaLogsNode createNodeFromLegacyConfig(
            @NotNull String url,
            @Nullable String username,
            @Nullable String password,
            @Nullable String bearerToken,
            @Nullable String accountId,
            @Nullable String projectId) {
        Objects.requireNonNull(url, "url must not be null");

        VictoriaLogsNode node = new VictoriaLogsNode();
        node.setHost(url);
        node.setUserName(username);
        node.setPassword(password);
        node.setBearerToken(bearerToken);

        if (accountId != null && !accountId.isEmpty()) {
            node.setAccountId(accountId);
        }
        if (projectId != null && !projectId.isEmpty()) {
            node.setProjectId(projectId);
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
     * Resolves the list of VictoriaLogs nodes from configuration.
     *
     * <p>If explicit nodes are configured, they are returned as-is.
     * Otherwise, if a legacy single-URL is provided, a single node is created.
     */
    public static @NotNull List<VictoriaLogsNode> resolveNodes(
            @Nullable List<VictoriaLogsNode> nodes,
            @Nullable String url,
            @Nullable String username,
            @Nullable String password,
            @Nullable String bearerToken,
            @Nullable String accountId,
            @Nullable String projectId) {

        if (nodes != null && !nodes.isEmpty()) {
            return Collections.unmodifiableList(new ArrayList<>(nodes));
        }

        if (url != null && !url.isBlank()) {
            VictoriaLogsNode node = createNodeFromLegacyConfig(url, username, password, bearerToken, accountId, projectId);
            return List.of(node);
        }

        return List.of();
    }
}
