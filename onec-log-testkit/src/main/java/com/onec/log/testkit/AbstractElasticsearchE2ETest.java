package com.onec.log.testkit;

import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SuppressWarnings({"java:S1118", "java:S2068", "resource"})
public abstract class AbstractElasticsearchE2ETest {

    protected static final String ELASTICSEARCH_TEST_USERNAME = TestContainerImages.ELASTICSEARCH_TEST_USERNAME;
    protected static final String ELASTICSEARCH_TEST_PASSWORD = TestContainerImages.ELASTICSEARCH_TEST_PASSWORD;

    @Container
    protected static final ElasticsearchContainer elasticsearchContainer = new ElasticsearchContainer(TestContainerImages.elasticsearch())
            .withPassword(ELASTICSEARCH_TEST_PASSWORD)
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    protected static String getElasticsearchUrl() {
        if (!elasticsearchContainer.isRunning()) {
            throw new IllegalStateException("Elasticsearch container is not running");
        }
        return "https://" + elasticsearchContainer.getHttpHostAddress();
    }

}
