package com.onec.log.server.health;

import com.onec.log.exporter.loki.LokiAuthUtils;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import com.onec.log.starter.properties.OnecLogLokiProperties;

/**
 * Health indicator for Loki Push API connectivity.
 *
 * <p>Checks availability of the configured Loki instance by sending
 * {@code GET /ready} to the active node. Supports multi-node failover:
 * during initialization, each configured node is probed and the first
 * responsive node becomes the active node for subsequent health checks.
 *
 * <p>Only active when {@code onec.log.loki.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.loki", name = "enabled", havingValue = "true")
public class LokiHealthIndicator extends AbstractHttpHealthIndicator<LokiNode> {

    public LokiHealthIndicator(OnecLogProperties properties) {
        super(properties);
    }

    @Override
    protected String storageName() {
        return "Loki";
    }

    @Override
    protected boolean isStorageEnabled() {
        return properties.getLoki() != null && properties.getLoki().isEnabled();
    }

    @Override
    protected List<LokiNode> resolveNodes() {
        return resolveNodes(properties.getLoki());
    }

    @Override
    protected HttpClient createNodeHttpClient(LokiNode node, Duration connectTimeout, ExecutorService executor) {
        return LokiAuthUtils.createHttpClient(node, connectTimeout, executor);
    }

    @Override
    protected void addAuthentication(HttpRequest.Builder requestBuilder, LokiNode node) {
        LokiAuthUtils.addAuthentication(requestBuilder, node);
    }

    @Override
    protected void addExtraHeaders(HttpRequest.Builder requestBuilder, LokiNode node) {
        LokiAuthUtils.addTenantHeader(requestBuilder, node, properties.getLoki().getTenantId());
    }

    @Override
    protected URI buildHealthCheckUri(String host) {
        return buildUri(host, "/ready");
    }

    /**
     * Resolves the list of Loki nodes from configuration properties.
     *
     * <p>Delegates to {@link LokiAuthUtils#resolveNodes} for shared
     * legacy URL to node conversion logic.
     *
     * @param lokiConfig the Loki configuration; may be null
     * @return list of resolved nodes, possibly empty
     */
    static List<LokiNode> resolveNodes(OnecLogLokiProperties lokiConfig) {
        if (lokiConfig == null) {
            return List.of();
        }

        return LokiAuthUtils.resolveNodes(
                lokiConfig.getNodes(),
                lokiConfig.getUrl(),
                lokiConfig.getUsername(),
                lokiConfig.getPassword(),
                lokiConfig.getBearerToken(),
                lokiConfig.getTenantId()
        );
    }
}
