package com.onec.log.server.e2e;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.CountResponse;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.onec.log.core.util.SslUtils;
import com.onec.log.testkit.AbstractElasticsearchE2ETest;
import com.onec.log.testkit.BracketsNodeBuilder;
import com.onec.log.testkit.LogGenerator;
import com.onec.log.testkit.MockLogFileGenerator;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ElasticsearchExportE2ETest extends AbstractElasticsearchE2ETest {

    private static final String IB_DIR_NAME = "test_ib_es_dir";
    private static final String IB_NAME = "test_ib_es";
    private static Path staticTempDir;

    @DynamicPropertySource
    static void dynamicProperties(DynamicPropertyRegistry registry) throws IOException {
        staticTempDir = Files.createDirectories(Paths.get("target/e2e-temp-es-" + System.currentTimeMillis()).toAbsolutePath());
        
        // Prepare structure
        Path ibPath = staticTempDir.resolve(IB_DIR_NAME);
        Path logFolderPath = ibPath.resolve("1Cv8Log");
        Files.createDirectories(logFolderPath);

        // 1.1 Create 1CV8Clst.lst
        String clstContent = BracketsNodeBuilder.root()
                .add(1)
                .add(1)
                .addNode(n -> n
                        .add(1) // count
                        .addNode(ib -> ib
                                .add(IB_DIR_NAME) // 0: path
                                .add(0).add(0).add(0).add(0)
                                .add(IB_NAME) // 5: name
                        )
                )
                .build();
        Files.writeString(staticTempDir.resolve("1CV8Clst.lst"), clstContent);

        // 1.2 Create 1Cv8.lgf
        MockLogFileGenerator.generateLgfFile(logFolderPath.resolve("1Cv8.lgf"));

        registry.add("onec.log.storage-type", () -> "elasticsearch");
        registry.add("onec.log.elasticsearch.enabled", () -> "true");
        registry.add("onec.log.elasticsearch.nodes[0].host", () -> getElasticsearchUrl());
        registry.add("onec.log.elasticsearch.nodes[0].authentication-type", () -> "BASIC");
        registry.add("onec.log.elasticsearch.nodes[0].user-name", () -> ELASTICSEARCH_TEST_USERNAME);
        registry.add("onec.log.elasticsearch.nodes[0].password", () -> ELASTICSEARCH_TEST_PASSWORD);
        registry.add("onec.log.elasticsearch.nodes[0].ssl-verification-enabled", () -> "false");

        // Setup clst folders
        registry.add("onec.log.clst-folders[0].folder", () -> staticTempDir.toString());
        registry.add("onec.log.clst-folders[0].templates[0].mask", () -> ".*");
        registry.add("onec.log.clst-folders[0].templates[0].template", () -> "[IBNAME]");
        
        // Exporter settings
        registry.add("onec.log.portion", () -> 100);
        registry.add("onec.log.reading-timeout", () -> 1);

        // Isolate config file to prevent cross-test interference
        registry.add("onec.log.server.config-file", () -> staticTempDir.resolve("config.json").toString());
    }

    @Test
    void testFullExportPipelineToElasticsearch() throws Exception {
        // 1. Prepare .lgp file with events
        Path ibPath = staticTempDir.resolve(IB_DIR_NAME);
        Path logFolderPath = ibPath.resolve("1Cv8Log");
        Path lgpPath = logFolderPath.resolve("23010100.lgp");
        LogGenerator.createValidLog(lgpPath, 10);

        // 2. Verify data in Elasticsearch (with polling)
        String indexPattern = IB_NAME + "-*";

        var credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(AuthScope.ANY,
                new UsernamePasswordCredentials(ELASTICSEARCH_TEST_USERNAME, ELASTICSEARCH_TEST_PASSWORD));
        var sslContext = SslUtils.createInsecureSslContext();

        try (RestClient restClient = RestClient.builder(HttpHost.create(getElasticsearchUrl()))
                .setHttpClientConfigCallback(httpClientBuilder -> httpClientBuilder
                        .setSSLContext(sslContext)
                        .setSSLHostnameVerifier(NoopHostnameVerifier.INSTANCE)
                        .setDefaultCredentialsProvider(credentialsProvider))
                .build();
             RestClientTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper());
             ElasticsearchClient client = new ElasticsearchClient(transport)) {

            // Wait for ExportersManager to pick up, export, and documents to appear
            await().atMost(30, TimeUnit.SECONDS)
                    .pollInterval(1, TimeUnit.SECONDS)
                    .untilAsserted(() -> {
                        // Refresh index to ensure documents are searchable
                        try {
                            client.indices().refresh(r -> r.index(indexPattern));
                        } catch (Exception _) {
                            // Index might not exist yet
                        }
                        CountResponse countResponse = client.count(c -> c.index(indexPattern));
                        Assertions.assertEquals(10, countResponse.count(), "Expected 10 items in Elasticsearch");
                    });
        }
    }
}
