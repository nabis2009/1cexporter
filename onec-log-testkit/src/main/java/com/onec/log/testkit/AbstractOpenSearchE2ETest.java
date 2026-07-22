package com.onec.log.testkit;

import org.opensearch.testcontainers.OpenSearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
@Testcontainers
@SuppressWarnings({"java:S1118", "java:S2068"})
public abstract class AbstractOpenSearchE2ETest {

    private static final String OPENSEARCH_TEST_USERNAME = TestContainerImages.OPENSEARCH_TEST_USERNAME;
    private static final String OPENSEARCH_TEST_PASSWORD = TestContainerImages.OPENSEARCH_TEST_PASSWORD;

    @Container
    protected static final OpenSearchContainer<?> openSearchContainer =
            new OpenSearchContainer<>(TestContainerImages.opensearch());

    protected static String getOpenSearchUrl() {
        if (!openSearchContainer.isRunning()) {
            throw new IllegalStateException("OpenSearch container is not running");
        }
        return openSearchContainer.getHttpHostAddress();
    }

    protected static String getOpenSearchUsername() {
        return OPENSEARCH_TEST_USERNAME;
    }

    protected static String getOpenSearchPassword() {
        return OPENSEARCH_TEST_PASSWORD;
    }
}
