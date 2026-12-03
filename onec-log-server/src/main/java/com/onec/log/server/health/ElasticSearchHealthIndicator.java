package com.onec.log.server.health;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchClientFactory;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.starter.OnecLogProperties;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@Component
@ConditionalOnProperty(prefix = "onec.log.elasticsearch", name = "enabled", havingValue = "true")
public class ElasticSearchHealthIndicator extends AbstractClientHealthIndicator<ElasticSearchHealthIndicator.ClientHolder> {

    private final OnecLogProperties properties;

    public ElasticSearchHealthIndicator(OnecLogProperties properties) {
        super(properties.getServer().getHealthCheckTimeoutSec(),
                properties.getServer().getHealthRefreshIntervalSec());
        this.properties = properties;
    }

    @Override
    protected ClientHolder createClient() throws Exception {
        List<ElasticSearchNode> nodes = resolveNodes();
        if (nodes.isEmpty()) {
            log.warn("Elasticsearch is enabled but no nodes configured");
            return null;
        }

        // Бюджет делится на ноды: раньше каждой доставался весь бюджет цикла, поэтому первая же
        // нода, упавшая по таймауту, не оставляла времени остальным.
        int perNodeTimeoutMs = Math.toIntExact(attemptBudget(nodes.size()).toMillis());

        for (ElasticSearchNode node : nodes) {
            RestClient newClient = null;
            try {
                HttpHost httpHost = HttpHost.create(node.getHost());
                RestClientBuilder builder = RestClient.builder(httpHost);
                ElasticSearchClientFactory.configureConnectionSecurity(builder, node);
                // Без явных таймаутов зависший узел держал бы поток проверки до таймаута сокета ОС,
                // а бюджет цикла соблюдается пропуском, а не прерыванием: задача, которую нечем
                // остановить, блокировала бы обновление health на минуты.
                builder.setRequestConfigCallback(cfg -> applyTimeouts(cfg, perNodeTimeoutMs));
                newClient = builder.build();

                int statusCode = newClient.performRequest(
                        new org.elasticsearch.client.Request("HEAD", "/")).getStatusLine().getStatusCode();
                if (statusCode == 200) {
                    log.info("Elasticsearch health indicator initialized with node: {}", node.getHost());
                    return new ClientHolder(newClient, node.getHost());
                }
                closeRestClientAsync(newClient);
            } catch (Exception e) {
                log.warn("Failed to connect to Elasticsearch node {}: {}", node.getHost(), e.getMessage());
                closeRestClientAsync(newClient);
            }
        }
        return null;
    }

    @Override
    protected Health doHealthCheck(ClientHolder holder) throws Exception {
        int statusCode = holder.client().performRequest(
                new org.elasticsearch.client.Request("HEAD", "/")).getStatusLine().getStatusCode();
        if (statusCode == 200) {
            return Health.up().withDetail("activeNode", holder.host()).build();
        }
        return Health.down().withDetail("error", "Elasticsearch returned status: " + statusCode).build();
    }

    @Override
    protected void closeClient(ClientHolder holder) throws IOException {
        holder.client().close();
    }

    @Override
    protected String storageName() {
        return "Elasticsearch";
    }

    private org.apache.http.client.config.RequestConfig.Builder applyTimeouts(
            org.apache.http.client.config.RequestConfig.Builder builder, int timeoutMs) {
        return builder
                .setConnectTimeout(timeoutMs)
                .setSocketTimeout(timeoutMs)
                .setConnectionRequestTimeout(timeoutMs);
    }

    private List<ElasticSearchNode> resolveNodes() {
        List<ElasticSearchNode> nodes = new ArrayList<>();

        if (properties.getElasticsearch().getNodes() != null && !properties.getElasticsearch().getNodes().isEmpty()) {
            nodes.addAll(properties.getElasticsearch().getNodes());
        } else if (properties.getElasticsearch().getUrl() != null && !properties.getElasticsearch().getUrl().isEmpty()) {
            ElasticSearchNode node = new ElasticSearchNode();
            node.setHost(properties.getElasticsearch().getUrl());
            node.setUserName(properties.getElasticsearch().getUsername());
            node.setPassword(properties.getElasticsearch().getPassword());
            if (node.getUserName() != null && !node.getUserName().isEmpty()) {
                node.setAuthenticationType(AuthenticationType.BASIC);
            } else {
                node.setAuthenticationType(AuthenticationType.NONE);
            }
            nodes.add(node);
        }

        return nodes;
    }

    /**
     * Закрывает забракованный клиент вне критического пути проверки.
     *
     * <p>{@code RestClient.close()} гасит {@code CloseableHttpAsyncClient} и дожидается остановки
     * I/O-реактора — операция ничем не ограничена по времени. Стоя внутри цикла, она съедала бюджет
     * уже <em>после</em> того, как все ноды отказали: в логах CI это выглядело как две мгновенные
     * ошибки подключения и «exceeded 5s budget» пятью секундами позже, то есть health публиковал
     * {@code timeout} вместо честной причины.
     *
     * <p>Виртуальный поток на забракованный клиент, а не общий executor: их не больше числа нод за
     * цикл, они короткоживущие, и очередь общего worker'а задержала бы следующую проверку.
     */
    private void closeRestClientAsync(RestClient restClient) {
        if (restClient == null) {
            return;
        }
        Thread.ofVirtual().name("elasticsearch-health-close").start(() -> {
            try {
                restClient.close();
            } catch (IOException e) {
                log.debug("Error closing Elasticsearch RestClient during node probe: {}", e.getMessage());
            }
        });
    }

    record ClientHolder(RestClient client, String host) {}
}
