package com.onec.log.server.health;

import com.onec.log.exporter.alloy.AlloyAuthUtils;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import com.onec.log.starter.properties.OnecLogAlloyProperties;

/**
 * Health indicator for Alloy OTLP HTTP connectivity.
 *
 * <p>Checks availability of the configured Alloy instance by sending
 * {@code GET /-/ready} to the active node. Supports multi-node failover:
 * during initialization, each configured node is probed and the first
 * responsive node becomes the active node for subsequent health checks.
 *
 * <p>Only active when {@code onec.log.alloy.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.alloy", name = "enabled", havingValue = "true")
public class AlloyHealthIndicator extends AbstractHttpHealthIndicator<AlloyNode> {

    public AlloyHealthIndicator(OnecLogProperties properties) {
        super(properties);
    }

    @Override
    protected String storageName() {
        return "Alloy";
    }

    @Override
    protected boolean isStorageEnabled() {
        return properties.getAlloy() != null && properties.getAlloy().isEnabled();
    }

    @Override
    protected List<AlloyNode> resolveNodes() {
        return resolveNodes(properties.getAlloy());
    }

    @Override
    protected HttpClient createNodeHttpClient(AlloyNode node, Duration connectTimeout, ExecutorService executor) {
        return AlloyAuthUtils.createHttpClient(node, connectTimeout, executor);
    }

    @Override
    protected void addAuthentication(HttpRequest.Builder requestBuilder, AlloyNode node) {
        AlloyAuthUtils.addAuthentication(requestBuilder, node);
    }

    @Override
    protected URI buildHealthCheckUri(String host) {
        return buildUri(host, "/-/ready");
    }

    /**
     * Resolves the list of Alloy nodes from configuration properties.
     *
     * <p>Delegates to {@link AlloyAuthUtils#resolveNodes} for shared
     * legacy URL to node conversion logic.
     *
     * @param alloyConfig the Alloy configuration; may be null
     * @return list of resolved nodes, possibly empty
     */
    static List<AlloyNode> resolveNodes(OnecLogAlloyProperties alloyConfig) {
        if (alloyConfig == null) {
            return List.of();
        }

        return AlloyAuthUtils.resolveNodes(
                alloyConfig.getNodes(),
                alloyConfig.getUrl(),
                alloyConfig.getUsername(),
                alloyConfig.getPassword(),
                alloyConfig.getBearerToken()
        );
    }
}
