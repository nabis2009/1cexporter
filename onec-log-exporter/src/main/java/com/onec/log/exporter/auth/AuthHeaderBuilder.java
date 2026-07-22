package com.onec.log.exporter.auth;

import com.onec.log.exporter.util.HttpClientFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpRequest;
import java.util.Objects;

/**
 * Shared logic for attaching an {@code Authorization} header to an HTTP request
 * builder based on the authentication settings carried by an
 * {@link AbstractStorageNode}.
 *
 * <p>Handles {@link AuthenticationType#NONE}, {@link AuthenticationType#BASIC}
 * and {@link AuthenticationType#BEARER}. For BEARER the token is supplied
 * explicitly because it lives on each concrete node type rather than on the
 * abstract base.
 *
 * <p>Intended for {@code LokiAuthUtils}, {@code AlloyAuthUtils},
 * {@code VictoriaLogsAuthUtils} — previously three near-identical copies.
 */
public final class AuthHeaderBuilder {

    private static final Logger log = LoggerFactory.getLogger(AuthHeaderBuilder.class);

    private AuthHeaderBuilder() {
    }

    /**
     * Attaches the Authorization header corresponding to the node's auth settings.
     *
     * @param builder      request builder to mutate; must not be null
     * @param node         node carrying authenticationType/username/password; must not be null
     * @param bearerToken  bearer token (may be null/empty → header skipped with warning)
     * @param storageName  label used in the "unsupported type" warning, e.g. "Loki"
     */
    public static void apply(HttpRequest.Builder builder,
                             AbstractStorageNode node,
                             String bearerToken,
                             String storageName) {
        Objects.requireNonNull(builder, "builder must not be null");
        Objects.requireNonNull(node, "node must not be null");

        AuthenticationType type = node.getAuthenticationType();
        if (type == null) {
            log.debug("Authentication type is null for node {}, skipping auth header", node.getHost());
            return;
        }

        switch (type) {
            case NONE -> {
                // no authentication required
            }
            case BASIC -> builder.header("Authorization",
                    HttpClientFactory.basicAuthHeader(node.getUserName(), node.getPassword()));
            case BEARER -> {
                if (bearerToken == null || bearerToken.isEmpty()) {
                    log.warn("Bearer authentication configured but bearerToken is missing");
                    return;
                }
                builder.header("Authorization", "Bearer " + bearerToken);
            }
            default -> log.warn("Unsupported authentication type {} for {}, skipping auth header",
                    type, storageName);
        }
    }
}
