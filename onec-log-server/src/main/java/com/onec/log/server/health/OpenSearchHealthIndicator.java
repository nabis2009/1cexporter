package com.onec.log.server.health;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.starter.OnecLogProperties;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.core5.http.HttpHost;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@Component
@ConditionalOnProperty(prefix = "onec.log.opensearch", name = "enabled", havingValue = "true")
public class OpenSearchHealthIndicator extends AbstractClientHealthIndicator<OpenSearchHealthIndicator.ClientHolder> {

    private final OnecLogProperties properties;

    public OpenSearchHealthIndicator(OnecLogProperties properties) {
        super(properties.getServer().getHealthCheckTimeoutSec(),
                properties.getServer().getHealthRefreshIntervalSec());
        this.properties = properties;
    }

    @Override
    protected ClientHolder createClient() throws Exception {
        List<OpenSearchNode> nodes = resolveNodes();
        if (nodes.isEmpty()) {
            log.warn("OpenSearch is enabled but no nodes configured");
            return null;
        }

        for (OpenSearchNode node : nodes) {
            try {
                HttpHost httpHost = HttpHost.create(node.getHost());
                ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder.builder(httpHost);
                configureAuthentication(builder, node);
                // Явные таймауты обязательны: бюджет цикла соблюдается пропуском, а не прерыванием,
                // поэтому зависший узел иначе заморозил бы обновление health до таймаута сокета ОС.
                builder.setRequestConfigCallback(this::applyTimeouts);

                OpenSearchTransport transport = builder.build();
                OpenSearchClient client = new OpenSearchClient(transport);

                boolean alive = client.ping().value();
                if (alive) {
                    log.info("OpenSearch health indicator initialized with node: {}", node.getHost());
                    return new ClientHolder(transport, client, node.getHost());
                }
                transport.close();
            } catch (Exception e) {
                log.warn("Failed to connect to OpenSearch node {}: {}", node.getHost(), e.getMessage());
            }
        }
        return null;
    }

    @Override
    protected Health doHealthCheck(ClientHolder holder) throws Exception {
        boolean alive = holder.client().ping().value();
        if (alive) {
            return Health.up().withDetail("activeNode", holder.host()).build();
        }
        return Health.down().withDetail("error", "Ping returned false").build();
    }

    @Override
    protected void closeClient(ClientHolder holder) throws IOException {
        holder.transport().close();
    }

    @Override
    protected String storageName() {
        return "OpenSearch";
    }

    private org.apache.hc.client5.http.config.RequestConfig.Builder applyTimeouts(
            org.apache.hc.client5.http.config.RequestConfig.Builder builder) {
        long timeoutSec = properties.getServer().getHealthCheckTimeoutSec();
        return builder
                .setConnectTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(timeoutSec))
                .setResponseTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(timeoutSec))
                .setConnectionRequestTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(timeoutSec));
    }

    private List<OpenSearchNode> resolveNodes() {
        List<OpenSearchNode> nodes = new ArrayList<>();

        var opensearchConfig = properties.getOpensearch();
        if (opensearchConfig == null) {
            return nodes;
        }

        if (opensearchConfig.getNodes() != null && !opensearchConfig.getNodes().isEmpty()) {
            nodes.addAll(opensearchConfig.getNodes());
        } else if (opensearchConfig.getUrl() != null && !opensearchConfig.getUrl().isEmpty()) {
            OpenSearchNode node = new OpenSearchNode();
            node.setHost(opensearchConfig.getUrl());
            node.setUserName(opensearchConfig.getUsername());
            node.setPassword(opensearchConfig.getPassword());

            if (node.getUserName() != null && !node.getUserName().isEmpty()) {
                node.setAuthenticationType(AuthenticationType.BASIC);
            } else {
                node.setAuthenticationType(AuthenticationType.NONE);
            }
            nodes.add(node);
        }

        return nodes;
    }

    private void configureAuthentication(ApacheHttpClient5TransportBuilder builder, OpenSearchNode node) {
        if (node.getAuthenticationType() == AuthenticationType.BASIC) {
            builder.setHttpClientConfigCallback(httpClientBuilder -> {
                BasicCredentialsProvider credentialsProvider = new BasicCredentialsProvider();
                credentialsProvider.setCredentials(
                        new AuthScope(null, -1),
                        new UsernamePasswordCredentials(
                                node.getUserName() != null ? node.getUserName() : "",
                                node.getPassword() != null ? node.getPassword().toCharArray() : new char[0]
                        )
                );
                return httpClientBuilder.setDefaultCredentialsProvider(credentialsProvider);
            });
        }
    }

    record ClientHolder(OpenSearchTransport transport, OpenSearchClient client, String host) {}
}
