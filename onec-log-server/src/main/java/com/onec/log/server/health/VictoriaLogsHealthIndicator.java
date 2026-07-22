package com.onec.log.server.health;

import com.onec.log.exporter.victorialogs.VictoriaLogsAuthUtils;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import com.onec.log.starter.properties.OnecLogVictoriaLogsProperties;

/**
 * Health indicator for VictoriaLogs connectivity.
 *
 * <p>Checks availability of the configured VictoriaLogs instance by sending
 * {@code GET /health} to the active node.
 *
 * <p>Only active when {@code onec.log.victorialogs.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.victorialogs", name = "enabled", havingValue = "true")
public class VictoriaLogsHealthIndicator extends AbstractHttpHealthIndicator<VictoriaLogsNode> {

    public VictoriaLogsHealthIndicator(OnecLogProperties properties) {
        super(properties);
    }

    @Override
    protected String storageName() {
        return "VictoriaLogs";
    }

    @Override
    protected boolean isStorageEnabled() {
        return properties.getVictorialogs() != null && properties.getVictorialogs().isEnabled();
    }

    @Override
    protected List<VictoriaLogsNode> resolveNodes() {
        return resolveNodes(properties.getVictorialogs());
    }

    @Override
    protected HttpClient createNodeHttpClient(VictoriaLogsNode node, Duration connectTimeout, ExecutorService executor) {
        return VictoriaLogsAuthUtils.createHttpClient(node, connectTimeout, executor);
    }

    @Override
    protected void addAuthentication(HttpRequest.Builder requestBuilder, VictoriaLogsNode node) {
        VictoriaLogsAuthUtils.addAuthentication(requestBuilder, node);
    }

    @Override
    protected void addExtraHeaders(HttpRequest.Builder requestBuilder, VictoriaLogsNode node) {
        VictoriaLogsAuthUtils.addTenantHeaders(requestBuilder, node,
                properties.getVictorialogs().getAccountId(),
                properties.getVictorialogs().getProjectId());
    }

    @Override
    protected URI buildHealthCheckUri(String host) {
        return buildUri(host, "/health");
    }

    static List<VictoriaLogsNode> resolveNodes(OnecLogVictoriaLogsProperties vlConfig) {
        if (vlConfig == null) {
            return List.of();
        }

        return VictoriaLogsAuthUtils.resolveNodes(
                vlConfig.getNodes(),
                vlConfig.getUrl(),
                vlConfig.getUsername(),
                vlConfig.getPassword(),
                vlConfig.getBearerToken(),
                vlConfig.getAccountId(),
                vlConfig.getProjectId()
        );
    }
}
