package com.onec.log.server.health;

import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.starter.OnecLogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Health indicator for Logstash TCP input connectivity.
 *
 * <p>Checks availability of the configured Logstash instance by establishing
 * a TCP socket connection to the active node. Supports multi-node failover:
 * during health check, each configured node is probed and the first
 * responsive node is reported as the active node.
 *
 * <p>Only active when {@code onec.log.logstash.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.logstash", name = "enabled", havingValue = "true")
public class LogstashHealthIndicator implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(LogstashHealthIndicator.class);
    private static final String DETAIL_ERROR = "error";
    private static final String DETAIL_MESSAGE = "message";
    private static final String DETAIL_ACTIVE_NODE = "activeNode";

    private final OnecLogProperties properties;
    private final int healthCheckTimeoutMs;

    public LogstashHealthIndicator(OnecLogProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        // Умножение в long, сужение — через toIntExact: см. тот же расчёт в
        // ElasticSearchHealthIndicator. Диапазон гарантирует @Max на healthCheckTimeoutSec.
        this.healthCheckTimeoutMs = Math.toIntExact(properties.getServer().getHealthCheckTimeoutSec() * 1000L);
    }

    @Override
    public Health health() {
        if (!isStorageEnabled()) {
            return Health.unknown()
                    .withDetail(DETAIL_MESSAGE, "Logstash storage is not enabled")
                    .build();
        }

        List<LogstashNode> nodes = resolveNodes();
        if (nodes.isEmpty()) {
            return Health.down()
                    .withDetail(DETAIL_ERROR, "No available Logstash nodes")
                    .build();
        }

        for (LogstashNode node : nodes) {
            String hostName = node.getHostName();
            int port = node.getPort();

            try (var socket = new Socket()) {
                long start = System.nanoTime();
                socket.connect(new InetSocketAddress(hostName, port), healthCheckTimeoutMs);
                long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

                return Health.up()
                        .withDetail(DETAIL_ACTIVE_NODE, hostName + ":" + port)
                        .withDetail("pingMs", pingMs)
                        .build();
            } catch (IOException e) {
                log.warn("Failed to connect to Logstash node {}:{}: {}", hostName, port, e.getMessage());
            }
        }

        return Health.down()
                .withDetail(DETAIL_ERROR, "All Logstash nodes are unreachable")
                .build();
    }

    private boolean isStorageEnabled() {
        return properties.getLogstash() != null && properties.getLogstash().isEnabled();
    }

    private List<LogstashNode> resolveNodes() {
        var logstashConfig = properties.getLogstash();
        if (logstashConfig == null) {
            return List.of();
        }

        if (logstashConfig.getNodes() != null && !logstashConfig.getNodes().isEmpty()) {
            return new ArrayList<>(logstashConfig.getNodes());
        }

        if (logstashConfig.getUrl() != null && !logstashConfig.getUrl().isEmpty()) {
            LogstashNode node = new LogstashNode();
            node.setHost(logstashConfig.getUrl());
            return List.of(node);
        }

        return List.of();
    }
}
