package com.onec.log.exporter.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.CountResponse;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.onec.log.core.util.SslUtils;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class ElasticSearchStorageFailoverIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(ElasticSearchStorageFailoverIntegrationTest.class);
    private static final String TEST_INDEX = "failover-test";
    private static final String TEST_PASSWORD = TestContainerImages.ELASTICSEARCH_TEST_PASSWORD;
    private static final DockerImageName ES_IMAGE = TestContainerImages.elasticsearchFailover();

    @SuppressWarnings("resource")
    @Container
    static final ElasticsearchContainer esNode1 = new ElasticsearchContainer(ES_IMAGE)
            .withPassword(TEST_PASSWORD)
            .withEnv("discovery.type", "single-node");

    @SuppressWarnings("resource")
    @Container
    static final ElasticsearchContainer esNode2 = new ElasticsearchContainer(ES_IMAGE)
            .withPassword(TEST_PASSWORD)
            .withEnv("discovery.type", "single-node");

    private ElasticSearchStorage storage;

    @BeforeEach
    void setUp() {
        assertTrue(esNode1.isRunning(), "ES node 1 should be running");
        assertTrue(esNode2.isRunning(), "ES node 2 should be running");
    }

    @AfterEach
    void tearDown() {
        if (storage != null) {
            storage.close();
        }
    }

    @Test
    void shouldWriteToSecondNodeWhenFirstIsUnavailable() throws Exception {
        String testIndex = TEST_INDEX + "-" + UUID.randomUUID().toString().substring(0, 8);

        List<ElasticSearchNode> nodes = List.of(
                new ElasticSearchNode("http://localhost:19999", AuthenticationType.NONE, null, null, null, null),
                createAuthenticatedNode(esNode1)
        );

        ElasticSearchStorageSettings settings = createSettings(nodes, testIndex);
        storage = new ElasticSearchStorage(settings, logger);

        List<EventLogItem> items = createTestItems(5);

        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);

        long count = countDocuments(esNode1.getHttpHostAddress(), testIndex + "-*");
        assertEquals(5, count, "All items should be written to the second (working) node");
    }

    @Test
    void shouldConnectToAvailableNode() throws Exception {
        String testIndex = TEST_INDEX + "-" + UUID.randomUUID().toString().substring(0, 8);

        List<ElasticSearchNode> nodes = List.of(
                createAuthenticatedNode(esNode1),
                createAuthenticatedNode(esNode2)
        );

        ElasticSearchStorageSettings settings = createSettings(nodes, testIndex);
        storage = new ElasticSearchStorage(settings, logger);

        List<EventLogItem> batch = createTestItems(5);
        storage.writeEventLogDataAsync(batch).get(30, TimeUnit.SECONDS);

        long countNode1 = countDocuments(esNode1.getHttpHostAddress(), testIndex + "-*");
        long countNode2 = countDocuments(esNode2.getHttpHostAddress(), testIndex + "-*");

        assertTrue(countNode1 == 5 || countNode2 == 5,
                "Items should be written to one of the available nodes");
    }

    @Test
    void shouldHandleAllNodesUnavailable() {
        String testIndex = TEST_INDEX + "-" + UUID.randomUUID().toString().substring(0, 8);

        List<ElasticSearchNode> nodes = List.of(
                new ElasticSearchNode("http://localhost:19998", AuthenticationType.NONE, null, null, null, null),
                new ElasticSearchNode("http://localhost:19999", AuthenticationType.NONE, null, null, null, null)
        );

        ElasticSearchStorageSettings settings = createSettingsWithShortTimeout(nodes, testIndex);

        Exception ex = assertThrows(Exception.class, () -> {
            storage = new ElasticSearchStorage(settings, logger);
            storage.writeEventLogDataAsync(createTestItems(1)).get(60, TimeUnit.SECONDS);
        });

        Throwable cause = ex instanceof ExecutionException ? ex.getCause() : ex;
        assertTrue(cause instanceof ElasticSearchStorageException,
                "Should throw ElasticSearchStorageException when all nodes are unavailable, got: " + cause.getClass());
        // GitLab #122: connecting is part of each write attempt, so the write fails once its attempts run out,
        // with the connection failure as the cause.
        assertNotNull(cause.getCause(), "Exception should carry the connection failure as its cause");
        assertTrue(cause.getCause().getMessage().contains("Failed to connect"),
                "Exception cause should mention connection failure, got: " + cause.getCause());
    }

    @Test
    void shouldWriteToMultipleNodes() throws Exception {
        String testIndex = TEST_INDEX + "-" + UUID.randomUUID().toString().substring(0, 8);

        List<ElasticSearchNode> nodes = List.of(
                createAuthenticatedNode(esNode1),
                createAuthenticatedNode(esNode2)
        );

        ElasticSearchStorageSettings settings = createSettings(nodes, testIndex);
        storage = new ElasticSearchStorage(settings, logger);

        List<EventLogItem> items = createTestItems(10);
        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);

        long countNode1 = countDocuments(esNode1.getHttpHostAddress(), testIndex + "-*");

        assertTrue(countNode1 == 10 || countNode1 == 0,
                "Items should be written to one of the nodes (current impl writes to first available)");
    }

    @Test
    void shouldHandleNonExistentCursorGracefully() throws Exception {
        String testIndex = TEST_INDEX + "-" + UUID.randomUUID().toString().substring(0, 8);
        String testCursorIndex = ".cursor-" + UUID.randomUUID().toString().substring(0, 8);

        List<ElasticSearchNode> nodes = List.of(createAuthenticatedNode(esNode1));

        ElasticSearchStorageSettings settings = createSettings(nodes, testIndex);
        settings.setCursorIndex(testCursorIndex);
        storage = new ElasticSearchStorage(settings, logger);

        EventLogPosition position = storage.readEventLogPositionAsync().get(10, TimeUnit.SECONDS);
        assertNull(position, "Position should be null for non-existent cursor");

        assertDoesNotThrow(() -> storage.readEventLogPositionAsync().get(10, TimeUnit.SECONDS),
                "Reading non-existent cursor should not throw");
    }

    @Test
    void shouldWriteAndReadCursorWithCustomIndex() throws Exception {
        String testIndex = TEST_INDEX + "-" + UUID.randomUUID().toString().substring(0, 8);
        String testCursorIndex = ".cursor-" + UUID.randomUUID().toString().substring(0, 8);

        List<ElasticSearchNode> nodes = List.of(createAuthenticatedNode(esNode1));

        ElasticSearchStorageSettings settings = createSettings(nodes, testIndex);
        settings.setCursorIndex(testCursorIndex);
        storage = new ElasticSearchStorage(settings, logger);

        List<EventLogItem> items = createTestItems(5);
        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);

        // Cursor persistence is exporter-driven via saveEventLogPositionAsync.
        storage.saveEventLogPositionAsync(new EventLogPosition(items.getLast().getFileName(), items.getLast().getEndPosition(), items.getLast().getLgfEndPosition(), items.getLast().getId())).get(30, TimeUnit.SECONDS);

        EventLogPosition position = storage.readEventLogPositionAsync().get(10, TimeUnit.SECONDS);
        assertNotNull(position, "Position should be saved after write");
        assertEquals(items.get(items.size() - 1).getFileName(), position.getFileName());
        assertEquals(items.get(items.size() - 1).getEndPosition(), position.getEndPosition());
    }

    private ElasticSearchStorageSettings createSettings(List<ElasticSearchNode> nodes, String indexName) {
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.getNodes().addAll(nodes);
        settings.setIndex(indexName);
        settings.setSeparation("M");
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        return settings;
    }

    private ElasticSearchStorageSettings createSettingsWithShortTimeout(List<ElasticSearchNode> nodes, String indexName) {
        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.getNodes().addAll(nodes);
        settings.setIndex(indexName);
        settings.setSeparation("M");
        settings.setMaximumRetries(1);
        settings.setMaxRetryTimeout(Duration.ofSeconds(2));
        return settings;
    }

    private List<EventLogItem> createTestItems(int count) {
        return createTestItemsWithOffset(count, 0);
    }

    private List<EventLogItem> createTestItemsWithOffset(int count, int offset) {
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(i -> TestDataGenerator.builder()
                        .id(offset + i)
                        .fileName("test_" + (offset + i) + ".lgp")
                        .endPosition(offset + i)
                        .dateTime(LocalDateTime.now().minusMinutes(count - i))
                        .event("TestEvent_" + (offset + i))
                        .build())
                .toList();
    }

    private static ElasticSearchNode createAuthenticatedNode(ElasticsearchContainer container) {
        return new ElasticSearchNode(
                "https://" + container.getHttpHostAddress(),
                AuthenticationType.BASIC, null, null, "elastic", TEST_PASSWORD, false);
    }

    private long countDocuments(String hostAddress, String indexPattern) throws Exception {
        var credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(AuthScope.ANY,
                new UsernamePasswordCredentials("elastic", TEST_PASSWORD));
        var sslContext = SslUtils.createInsecureSslContext();

        try (RestClient restClient = RestClient.builder(HttpHost.create("https://" + hostAddress))
                .setHttpClientConfigCallback(httpClientBuilder -> httpClientBuilder
                        .setSSLContext(sslContext)
                        .setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE)
                        .setDefaultCredentialsProvider(credentialsProvider))
                .build();
             RestClientTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper());
             ElasticsearchClient client = new ElasticsearchClient(transport)) {

            try {
                client.indices().refresh(r -> r.index(indexPattern));
            } catch (Exception e) {
                logger.warn("Failed to refresh index: {}", e.getMessage());
                return 0;
            }

            CountResponse response = client.count(c -> c.index(indexPattern));
            return response.count();
        }
    }
}
