package com.onec.log.testkit;

import org.testcontainers.utility.DockerImageName;

/**
 * Central catalog of Docker images used by Testcontainers IT/E2E suites.
 *
 * <p>Image tags are kept aligned with {@code smoke-test/compose.smoke-test.yaml} and
 * {@code dev/compose.dev.yaml} (enforced by {@code TestContainerImagesTest}).
 */
public final class TestContainerImages {

    private static final String CLICKHOUSE_PATH = "clickhouse/clickhouse-server";
    private static final String CLICKHOUSE_TAG = "25.8";
    private static final String ELASTICSEARCH_PATH = "elasticsearch/elasticsearch";
    private static final String ELASTICSEARCH_TAG = "9.3.1";
    private static final String ELASTIC_REGISTRY = "docker.elastic.co";
    private static final String OPENSEARCH_PATH = "opensearchproject/opensearch";
    private static final String OPENSEARCH_TAG = "3.5.0";
    private static final String LOGSTASH_PATH = "logstash/logstash";
    private static final String LOGSTASH_TAG = "9.3.1";
    private static final String LOKI_PATH = "grafana/loki";
    private static final String LOKI_TAG = "3.6.7";
    private static final String ALLOY_PATH = "grafana/alloy";
    private static final String ALLOY_TAG = "v1.13.0";
    private static final String VICTORIALOGS_PATH = "victoriametrics/victoria-logs";
    private static final String VICTORIALOGS_TAG = "v1.48.0";
    private static final String PROXY_DOCKER_HUB = "testcontainers.nexus.docker.hub";
    private static final String PROXY_DOCKER_ELASTIC = "testcontainers.nexus.docker.elastic";

    public static final String ELASTICSEARCH_TEST_USERNAME = "elastic";
    public static final String ELASTICSEARCH_TEST_PASSWORD = "testpassword";
    public static final String OPENSEARCH_TEST_USERNAME = "admin";
    public static final String OPENSEARCH_TEST_PASSWORD = "admin";

    private TestContainerImages() {
    }

    public static DockerImageName clickhouse() {
        return resolveImage(PROXY_DOCKER_HUB, null, CLICKHOUSE_PATH, CLICKHOUSE_TAG, null);
    }

    public static DockerImageName elasticsearch() {
        return resolveImage(PROXY_DOCKER_ELASTIC, ELASTIC_REGISTRY, ELASTICSEARCH_PATH, ELASTICSEARCH_TAG, null);
    }

    public static DockerImageName elasticsearchFailover() {
        return elasticsearch();
    }

    public static DockerImageName opensearch() {
        return resolveImage(PROXY_DOCKER_HUB, null, OPENSEARCH_PATH, OPENSEARCH_TAG, OPENSEARCH_PATH);
    }

    public static DockerImageName logstash() {
        return resolveImage(PROXY_DOCKER_ELASTIC, ELASTIC_REGISTRY, LOGSTASH_PATH, LOGSTASH_TAG, null);
    }

    public static DockerImageName loki() {
        return resolveImage(PROXY_DOCKER_HUB, null, LOKI_PATH, LOKI_TAG, null);
    }

    public static DockerImageName alloy() {
        return resolveImage(PROXY_DOCKER_HUB, null, ALLOY_PATH, ALLOY_TAG, null);
    }

    public static DockerImageName victorialogs() {
        return resolveImage(PROXY_DOCKER_HUB, null, VICTORIALOGS_PATH, VICTORIALOGS_TAG, null);
    }

    private static DockerImageName resolveImage(String proxyProperty, String originalRegistry,
                                                String path, String tag, String compatibleWith) {
        String proxy = System.getProperty(proxyProperty);
        String image;
        if (proxy != null) {
            image = proxy + "/" + path + ":" + tag;
        } else if (originalRegistry != null) {
            image = originalRegistry + "/" + path + ":" + tag;
        } else {
            image = path + ":" + tag;
        }
        DockerImageName imageName = DockerImageName.parse(image);
        if (originalRegistry != null) {
            imageName = imageName.asCompatibleSubstituteFor(originalRegistry + "/" + path);
        } else if (compatibleWith != null) {
            imageName = imageName.asCompatibleSubstituteFor(compatibleWith);
        }
        return imageName;
    }
}
