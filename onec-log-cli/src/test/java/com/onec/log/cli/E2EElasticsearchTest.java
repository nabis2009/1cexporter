package com.onec.log.cli;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.CountResponse;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.onec.log.cli.commands.ExportCommand;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.util.SslUtils;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.parser.reader.LgpReaderConfig;
import com.onec.log.testkit.AbstractElasticsearchE2ETest;
import com.onec.log.testkit.MockLogFileGenerator;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import picocli.CommandLine;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
class E2EElasticsearchTest extends AbstractElasticsearchE2ETest {

    @Autowired
    private ExportCommand exportCommand;

    @Autowired
    private CommandLine.IFactory factory;

    @TempDir
    Path tempDir;

    @Test
    void shouldExportLogsToElasticsearch() throws Exception {
        Path lgpPath = tempDir.resolve("1Cv8.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        MockLogFileGenerator.generateLgfFile(lgfPath);
        MockLogFileGenerator.generateLgpFile(lgpPath, 100);

        int actualCount = 0;
        try (LgfReader lgfReader = new LgfReader(lgfPath.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {
            while (reader.readNextEventLogItem(CancellationToken.NONE) != null) {
                actualCount++;
            }
        }
        assertEquals(100, actualCount, "Generated file should contain 100 events");

        CommandLine cmd = new CommandLine(exportCommand, factory);
        int exitCode = cmd.execute(
                lgpPath.toString(),
                "--target", "elasticsearch",
                "--es-hosts", getElasticsearchUrl(),
                "--es-user", ELASTICSEARCH_TEST_USERNAME,
                "--es-password", ELASTICSEARCH_TEST_PASSWORD,
                "--es-insecure",
                "--es-index", "test-events"
        );

        assertEquals(0, exitCode);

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
             RestClientTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper())) {

            @SuppressWarnings("resource")
            ElasticsearchClient client = new ElasticsearchClient(transport);

            client.indices().refresh(r -> r.index("test-events-all"));

            CountResponse countResponse = client.count(c -> c.index("test-events-all"));
            assertEquals(100, countResponse.count(), "Expected 100 items in Elasticsearch");
        }
    }
}
