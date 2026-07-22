package com.onec.log.exporter.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.core.util.SslUtils;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.model.EventLogItem;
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

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class ElasticSearchEventLogQueryServiceIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(ElasticSearchEventLogQueryServiceIntegrationTest.class);
    private static final String TEST_PASSWORD = TestContainerImages.ELASTICSEARCH_TEST_PASSWORD;

    @SuppressWarnings("resource")
    @Container
    static final ElasticsearchContainer esContainer = new ElasticsearchContainer(TestContainerImages.elasticsearch())
            .withPassword(TEST_PASSWORD)
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    private ElasticSearchStorage storage;
    private ElasticSearchEventLogQueryService queryService;
    private String testIndex;

    @BeforeEach
    void setUp() {
        testIndex = "query-test-" + UUID.randomUUID().toString().substring(0, 8);
        ElasticSearchStorageSettings settings = createSettings(testIndex);

        storage = new ElasticSearchStorage(settings, logger);
        queryService = new ElasticSearchEventLogQueryService(settings, null);
    }

    @AfterEach
    void tearDown() {
        if (queryService != null) {
            queryService.close();
        }
        if (storage != null) {
            storage.close();
        }
    }

    @Test
    void roundTrip_writeAndSearch() throws Exception {
        List<EventLogItem> items = createItemsWithSequentialDates(5, LocalDateTime.of(2024, 6, 15, 10, 0));

        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults())
                .get(30, TimeUnit.SECONDS);

        assertEquals(5, result.totalCount());
        assertEquals(5, result.items().size());
    }

    @Test
    void searchByEvent() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1).fileName("test_1.lgp").endPosition(1)
                        .dateTime(baseTime.plusMinutes(1))
                        .event("_$Data$_.Update").build(),
                TestDataGenerator.builder()
                        .id(2).fileName("test_2.lgp").endPosition(2)
                        .dateTime(baseTime.plusMinutes(2))
                        .event("_$Data$_.Update").build(),
                TestDataGenerator.builder()
                        .id(3).fileName("test_3.lgp").endPosition(3)
                        .dateTime(baseTime.plusMinutes(3))
                        .event("_$Session$_.Start").build(),
                TestDataGenerator.builder()
                        .id(4).fileName("test_4.lgp").endPosition(4)
                        .dateTime(baseTime.plusMinutes(4))
                        .event("_$Session$_.Start").build(),
                TestDataGenerator.builder()
                        .id(5).fileName("test_5.lgp").endPosition(5)
                        .dateTime(baseTime.plusMinutes(5))
                        .event("_$Session$_.End").build()
        );

        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .event("_$Data$_.Update")
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).get(30, TimeUnit.SECONDS);

        assertEquals(2, result.totalCount());
        assertEquals(2, result.items().size());
        assertTrue(result.items().stream().allMatch(i -> "_$Data$_.Update".equals(i.getEvent())));
    }

    @Test
    void searchByUser() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1).fileName("test_1.lgp").endPosition(1)
                        .dateTime(baseTime.plusMinutes(1))
                        .user("Admin").event("Event1").build(),
                TestDataGenerator.builder()
                        .id(2).fileName("test_2.lgp").endPosition(2)
                        .dateTime(baseTime.plusMinutes(2))
                        .user("Admin").event("Event2").build(),
                TestDataGenerator.builder()
                        .id(3).fileName("test_3.lgp").endPosition(3)
                        .dateTime(baseTime.plusMinutes(3))
                        .user("Operator").event("Event3").build(),
                TestDataGenerator.builder()
                        .id(4).fileName("test_4.lgp").endPosition(4)
                        .dateTime(baseTime.plusMinutes(4))
                        .user("Operator").event("Event4").build(),
                TestDataGenerator.builder()
                        .id(5).fileName("test_5.lgp").endPosition(5)
                        .dateTime(baseTime.plusMinutes(5))
                        .user("Guest").event("Event5").build()
        );

        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .user("Admin")
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).get(30, TimeUnit.SECONDS);

        assertEquals(2, result.totalCount());
        assertEquals(2, result.items().size());
        assertTrue(result.items().stream().allMatch(i -> "Admin".equals(i.getUser())));
    }

    @Test
    void searchByComment() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1).fileName("test_1.lgp").endPosition(1)
                        .dateTime(baseTime.plusMinutes(1))
                        .comment("important task completed").event("Event1").build(),
                TestDataGenerator.builder()
                        .id(2).fileName("test_2.lgp").endPosition(2)
                        .dateTime(baseTime.plusMinutes(2))
                        .comment("important task started").event("Event2").build(),
                TestDataGenerator.builder()
                        .id(3).fileName("test_3.lgp").endPosition(3)
                        .dateTime(baseTime.plusMinutes(3))
                        .comment("regular operation").event("Event3").build()
        );

        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .comment("important task")
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).get(30, TimeUnit.SECONDS);

        assertEquals(2, result.totalCount());
        assertEquals(2, result.items().size());
        assertTrue(result.items().stream()
                .allMatch(i -> i.getComment() != null && i.getComment().contains("important task")));
    }

    @Test
    void pagination() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);
        List<EventLogItem> items = createItemsWithSequentialDates(10, baseTime);

        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .offset(2)
                .limit(3)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).get(30, TimeUnit.SECONDS);

        assertEquals(10, result.totalCount());
        assertEquals(3, result.items().size());
        assertEquals(2, result.offset());
        assertEquals(3, result.limit());
        assertTrue(result.hasMore());
    }

    @Test
    void countEvents() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);
        List<EventLogItem> items = createItemsWithSequentialDates(7, baseTime);

        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        Long count = queryService.countEvents(EventLogSearchCriteria.defaults()).get(30, TimeUnit.SECONDS);

        assertEquals(7L, count);
    }

    @Test
    void countEventsWithFilter() throws Exception {
        LocalDateTime baseTime = LocalDateTime.of(2024, 6, 15, 10, 0);

        List<EventLogItem> items = List.of(
                TestDataGenerator.builder()
                        .id(1).fileName("test_1.lgp").endPosition(1)
                        .dateTime(baseTime.plusMinutes(1))
                        .event("_$Data$_.Update").computer("Server01").build(),
                TestDataGenerator.builder()
                        .id(2).fileName("test_2.lgp").endPosition(2)
                        .dateTime(baseTime.plusMinutes(2))
                        .event("_$Data$_.Update").computer("Server01").build(),
                TestDataGenerator.builder()
                        .id(3).fileName("test_3.lgp").endPosition(3)
                        .dateTime(baseTime.plusMinutes(3))
                        .event("_$Session$_.Start").computer("Server02").build(),
                TestDataGenerator.builder()
                        .id(4).fileName("test_4.lgp").endPosition(4)
                        .dateTime(baseTime.plusMinutes(4))
                        .event("_$Session$_.Start").computer("Server02").build(),
                TestDataGenerator.builder()
                        .id(5).fileName("test_5.lgp").endPosition(5)
                        .dateTime(baseTime.plusMinutes(5))
                        .event("_$Session$_.End").computer("Server03").build()
        );

        storage.writeEventLogDataAsync(items).get(30, TimeUnit.SECONDS);
        refreshIndex(testIndex + "-*");

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .event("_$Data$_.Update")
                .build();

        Long count = queryService.countEvents(criteria).get(30, TimeUnit.SECONDS);

        assertEquals(2L, count);
    }

    @Test
    void emptyResult() throws Exception {
        EventLogSearchResult result = queryService.searchEvents(EventLogSearchCriteria.defaults())
                .get(30, TimeUnit.SECONDS);

        assertEquals(0, result.totalCount());
        assertTrue(result.items().isEmpty());
    }

    // --- Helper methods ---

    private ElasticSearchStorageSettings createSettings(String indexName) {
        ElasticSearchNode node = new ElasticSearchNode(
                "https://" + esContainer.getHttpHostAddress(),
                AuthenticationType.BASIC, null, null, "elastic", TEST_PASSWORD, false);

        ElasticSearchStorageSettings settings = new ElasticSearchStorageSettings();
        settings.getNodes().add(node);
        settings.setIndex(indexName);
        settings.setSeparation("M");
        settings.setMaximumRetries(2);
        settings.setMaxRetryTimeout(Duration.ofSeconds(10));
        return settings;
    }

    private List<EventLogItem> createItemsWithSequentialDates(int count, LocalDateTime baseTime) {
        List<EventLogItem> items = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            items.add(TestDataGenerator.builder()
                    .id(i + 1)
                    .fileName("test_" + (i + 1) + ".lgp")
                    .endPosition(i + 1)
                    .dateTime(baseTime.plusMinutes(i + 1))
                    .event("Event_" + (i + 1))
                    .build());
        }
        return items;
    }

    private void refreshIndex(String indexPattern) throws Exception {
        var credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(AuthScope.ANY,
                new UsernamePasswordCredentials("elastic", TEST_PASSWORD));
        var sslContext = SslUtils.createInsecureSslContext();

        try (RestClient restClient = RestClient.builder(
                     HttpHost.create("https://" + esContainer.getHttpHostAddress()))
                     .setHttpClientConfigCallback(httpClientBuilder -> httpClientBuilder
                             .setSSLContext(sslContext)
                             .setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE)
                             .setDefaultCredentialsProvider(credentialsProvider))
                     .build();
             RestClientTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper())) {
            @SuppressWarnings("resource") // ElasticsearchClient is not AutoCloseable, transport handles cleanup
            ElasticsearchClient client = new ElasticsearchClient(transport);
            client.indices().refresh(r -> r.index(indexPattern));
        }
    }
}
