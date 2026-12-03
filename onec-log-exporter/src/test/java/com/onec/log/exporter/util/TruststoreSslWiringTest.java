package com.onec.log.exporter.util;

import com.onec.log.exporter.alloy.AlloyAuthUtils;
import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchClientFactory;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.logstash.LogstashStorageSettings;
import com.onec.log.exporter.loki.LokiAuthUtils;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.opensearch.OpenSearchClientFactory;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.victorialogs.VictoriaLogsAuthUtils;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import com.onec.log.testkit.TestDataGenerator;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.apache.http.HttpHost;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end TLS handshake tests proving that every storage backend in {@code onec-log-exporter}
 * wires {@code AbstractStorageNode#getTruststorePath()} / {@code getTruststorePassword()} into its
 * client {@link SSLContext}, handles empty passwords uniformly (falling back to JKS "changeit"),
 * and reports missing truststore files consistently (GitLab #157).
 */
@DisplayName("Truststore SSL wiring across all exporter backends (#157)")
class TruststoreSslWiringTest {

    private static final String SERVER_PASSWORD = "server-secret";
    private static final String PKCS12_PASSWORD = "client-p12-secret";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @TempDir
    static Path certDir;

    private static Path pemTruststore;
    private static Path jksDefaultPassTruststore;
    private static Path pkcs12Truststore;

    private static SSLContext serverSslContext;
    private static HttpsServer httpsServer;
    private static ExecutorService serverExecutor;
    private static String httpsBaseUrl;

    @BeforeAll
    static void setUpTlsFixtures() throws Exception {
        Path serverKeystore = certDir.resolve("server.p12");
        pemTruststore = certDir.resolve("ca.pem");
        jksDefaultPassTruststore = certDir.resolve("trust.jks");
        pkcs12Truststore = certDir.resolve("trust.p12");

        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();

        runKeytool(keytool, "-genkeypair",
                "-alias", "test-server",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "2",
                "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-keystore", serverKeystore.toString(),
                "-storetype", "PKCS12",
                "-storepass", SERVER_PASSWORD);

        runKeytool(keytool, "-exportcert",
                "-rfc",
                "-alias", "test-server",
                "-keystore", serverKeystore.toString(),
                "-storepass", SERVER_PASSWORD,
                "-file", pemTruststore.toString());

        runKeytool(keytool, "-importcert",
                "-noprompt",
                "-alias", "test-ca",
                "-file", pemTruststore.toString(),
                "-keystore", jksDefaultPassTruststore.toString(),
                "-storetype", "JKS",
                "-storepass", "changeit");

        runKeytool(keytool, "-importcert",
                "-noprompt",
                "-alias", "test-ca",
                "-file", pemTruststore.toString(),
                "-keystore", pkcs12Truststore.toString(),
                "-storetype", "PKCS12",
                "-storepass", PKCS12_PASSWORD);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var is = Files.newInputStream(serverKeystore)) {
            ks.load(is, SERVER_PASSWORD.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, SERVER_PASSWORD.toCharArray());
        serverSslContext = SSLContext.getInstance("TLS");
        serverSslContext.init(kmf.getKeyManagers(), null, null);

        httpsServer = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpsServer.setHttpsConfigurator(new HttpsConfigurator(serverSslContext));
        httpsServer.createContext("/", exchange -> {
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(body);
                }
            }
            exchange.close();
        });
        serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        httpsServer.setExecutor(serverExecutor);
        httpsServer.start();
        httpsBaseUrl = "https://127.0.0.1:" + httpsServer.getAddress().getPort();
    }

    @AfterAll
    static void tearDownTlsFixtures() {
        if (httpsServer != null) {
            httpsServer.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.close();
        }
    }

    private static void runKeytool(String... command) throws Exception {
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("keytool failed (rc=" + exitCode + "): " + output);
        }
    }

    // === HTTP backends (Loki, Alloy, VictoriaLogs via HttpClientFactory) ===

    @Test
    @DisplayName("HTTP backends fail TLS handshake without custom truststore")
    void httpBackendsRejectUntrustedCertWithoutTruststore() {
        LokiNode node = new LokiNode();
        node.setHost(httpsBaseUrl);
        HttpClient client = LokiAuthUtils.createHttpClient(node, TIMEOUT, null);
        HttpRequest req = HttpRequest.newBuilder(URI.create(httpsBaseUrl)).GET().timeout(TIMEOUT).build();

        assertThatThrownBy(() -> client.send(req, HttpResponse.BodyHandlers.discarding()))
                .isInstanceOf(SSLHandshakeException.class);
    }

    @Test
    @DisplayName("Loki / Alloy / VictoriaLogs accept PEM, PKCS12, and JKS with empty password")
    void httpBackendsCompleteHandshakeWithCustomTruststore() throws Exception {
        LokiNode lokiNode = new LokiNode();
        lokiNode.setHost(httpsBaseUrl);
        lokiNode.setTruststorePath(pemTruststore.toString());
        assertHttpsGet200(LokiAuthUtils.createHttpClient(lokiNode, TIMEOUT, null));

        AlloyNode alloyNode = new AlloyNode();
        alloyNode.setHost(httpsBaseUrl);
        alloyNode.setTruststorePath(pkcs12Truststore.toString());
        alloyNode.setTruststorePassword(PKCS12_PASSWORD);
        assertHttpsGet200(AlloyAuthUtils.createHttpClient(alloyNode, TIMEOUT, null));

        VictoriaLogsNode vlNode = new VictoriaLogsNode();
        vlNode.setHost(httpsBaseUrl);
        vlNode.setTruststorePath(jksDefaultPassTruststore.toString());
        vlNode.setTruststorePassword("");
        assertHttpsGet200(VictoriaLogsAuthUtils.createHttpClient(vlNode, TIMEOUT, null));
    }

    @Test
    @DisplayName("HTTP backends fail with 'Truststore file not found' when file is missing")
    void httpBackendsReportMissingTruststore() {
        LokiNode node = new LokiNode();
        node.setHost(httpsBaseUrl);
        node.setTruststorePath(certDir.resolve("missing.jks").toString());

        assertThatThrownBy(() -> HttpClientFactory.createHttpClient(node, TIMEOUT, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Truststore file not found");
    }

    @Test
    @DisplayName("sslVerificationEnabled=false takes precedence over truststore in HttpClientFactory")
    void httpBackendsInsecureTakesPrecedenceOverTruststore() throws Exception {
        LokiNode node = new LokiNode();
        node.setHost(httpsBaseUrl);
        node.setSslVerificationEnabled(false);
        node.setTruststorePath(certDir.resolve("missing.jks").toString());

        assertHttpsGet200(HttpClientFactory.createHttpClient(node, TIMEOUT, null));
    }

    private static void assertHttpsGet200(HttpClient client) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(httpsBaseUrl)).GET().timeout(TIMEOUT).build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
    }

    // === Elasticsearch ===

    @Test
    @DisplayName("ElasticSearchClientFactory wires PEM, PKCS12, and JKS (empty password) into RestClient")
    void elasticSearchWiresTruststoreIntoRestClient() throws Exception {
        // Without truststore — handshake fails
        ElasticSearchNode untrusted = new ElasticSearchNode();
        untrusted.setHost(httpsBaseUrl);
        assertThatThrownBy(() -> executeEsGet(untrusted))
                .isInstanceOf(IOException.class);

        // PEM
        ElasticSearchNode pemNode = new ElasticSearchNode();
        pemNode.setHost(httpsBaseUrl);
        pemNode.setTruststorePath(pemTruststore.toString());
        assertThat(executeEsGet(pemNode)).isEqualTo(200);

        // PKCS12 with password
        ElasticSearchNode p12Node = new ElasticSearchNode();
        p12Node.setHost(httpsBaseUrl);
        p12Node.setTruststorePath(pkcs12Truststore.toString());
        p12Node.setTruststorePassword(PKCS12_PASSWORD);
        assertThat(executeEsGet(p12Node)).isEqualTo(200);

        // JKS with empty password -> default "changeit"
        ElasticSearchNode jksNode = new ElasticSearchNode();
        jksNode.setHost(httpsBaseUrl);
        jksNode.setTruststorePath(jksDefaultPassTruststore.toString());
        jksNode.setTruststorePassword("");
        assertThat(executeEsGet(jksNode)).isEqualTo(200);
    }

    @Test
    @DisplayName("ElasticSearchClientFactory reports 'Truststore file not found' for missing file")
    void elasticSearchReportsMissingTruststore() {
        ElasticSearchNode node = new ElasticSearchNode();
        node.setHost(httpsBaseUrl);
        node.setTruststorePath(certDir.resolve("missing.jks").toString());

        RestClientBuilder builder = RestClient.builder(HttpHost.create(httpsBaseUrl));
        ElasticSearchClientFactory.configureConnectionSecurity(builder, node);

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Truststore file not found");
    }

    private static int executeEsGet(ElasticSearchNode node) throws IOException {
        RestClientBuilder builder = RestClient.builder(HttpHost.create(node.getHost()));
        ElasticSearchClientFactory.configureConnectionSecurity(builder, node);
        try (RestClient client = builder.build()) {
            return client.performRequest(new Request("GET", "/")).getStatusLine().getStatusCode();
        }
    }

    // === OpenSearch ===

    @Test
    @DisplayName("OpenSearchClientFactory wires PEM, PKCS12, and JKS (empty password) into transport")
    void openSearchWiresTruststoreIntoTransport() throws Exception {
        // Without truststore — ping fails on TLS handshake
        OpenSearchNode untrusted = new OpenSearchNode();
        untrusted.setHost(httpsBaseUrl);
        assertThatThrownBy(() -> executeOsPing(untrusted))
                .isInstanceOf(Exception.class);

        // PEM
        OpenSearchNode pemNode = new OpenSearchNode();
        pemNode.setHost(httpsBaseUrl);
        pemNode.setTruststorePath(pemTruststore.toString());
        assertThat(executeOsPing(pemNode)).isTrue();

        // PKCS12 with password
        OpenSearchNode p12Node = new OpenSearchNode();
        p12Node.setHost(httpsBaseUrl);
        p12Node.setTruststorePath(pkcs12Truststore.toString());
        p12Node.setTruststorePassword(PKCS12_PASSWORD);
        assertThat(executeOsPing(p12Node)).isTrue();

        // JKS with empty password -> default "changeit"
        OpenSearchNode jksNode = new OpenSearchNode();
        jksNode.setHost(httpsBaseUrl);
        jksNode.setTruststorePath(jksDefaultPassTruststore.toString());
        jksNode.setTruststorePassword("");
        assertThat(executeOsPing(jksNode)).isTrue();
    }

    @Test
    @DisplayName("OpenSearchClientFactory reports 'Truststore file not found' for missing file")
    void openSearchReportsMissingTruststore() throws Exception {
        OpenSearchNode node = new OpenSearchNode();
        node.setHost(httpsBaseUrl);
        node.setTruststorePath(certDir.resolve("missing.jks").toString());

        ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder
                .builder(org.apache.hc.core5.http.HttpHost.create(httpsBaseUrl));

        assertThatThrownBy(() -> OpenSearchClientFactory.configureAuthentication(builder, node))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Truststore file not found");
    }

    private static boolean executeOsPing(OpenSearchNode node) throws Exception {
        ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder
                .builder(org.apache.hc.core5.http.HttpHost.create(node.getHost()));
        OpenSearchClientFactory.configureAuthentication(builder, node);
        try (OpenSearchTransport transport = builder.build()) {
            return new OpenSearchClient(transport).ping().value();
        }
    }

    // === Logstash ===

    @Test
    @DisplayName("LogstashStorage wires PEM, PKCS12, and JKS with empty password (regression: #157) over TLS")
    void logstashWiresTruststoreOverTls(@TempDir Path cursorDir) throws Exception {
        // JKS with empty string password ("") used to fail in LogstashStorage because it passed
        // new char[0] instead of null, skipping the JKS default "changeit".
        assertLogstashTlsDelivery(cursorDir.resolve("jks.cursor"), jksDefaultPassTruststore.toString(), "");
        assertLogstashTlsDelivery(cursorDir.resolve("p12.cursor"), pkcs12Truststore.toString(), PKCS12_PASSWORD);
        assertLogstashTlsDelivery(cursorDir.resolve("pem.cursor"), pemTruststore.toString(), null);
    }

    @Test
    @DisplayName("LogstashStorage rejects untrusted server when ssl:// is enabled without truststore")
    void logstashRejectsUntrustedServerWithoutTruststore(@TempDir Path cursorDir) throws Exception {
        try (SSLServerSocket serverSocket = (SSLServerSocket) serverSslContext.getServerSocketFactory()
                .createServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))) {
            CompletableFuture<Void> acceptFuture = CompletableFuture.runAsync(() -> {
                try (SSLSocket s = (SSLSocket) serverSocket.accept()) {
                    s.startHandshake();
                } catch (IOException _) {
                    // Expected: client aborts handshake
                }
            });

            LogstashNode node = new LogstashNode();
            node.setHost("ssl://127.0.0.1:" + serverSocket.getLocalPort());
            node.setConnectTimeout(TIMEOUT);
            node.setSocketTimeout(TIMEOUT);

            LogstashStorageSettings settings = new LogstashStorageSettings();
            settings.setMaximumRetries(0);
            settings.getNodes().add(node);

            try (LogstashStorage storage = new LogstashStorage(settings, cursorDir.resolve("untrusted.cursor"))) {
                CompletableFuture<Void> write = storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal()));
                assertThat(write).isCompletedExceptionally();
            } finally {
                acceptFuture.cancel(true);
            }
        }
    }

    @Test
    @DisplayName("StorageSslUtils reports 'Truststore file not found' consistently for LogstashNode")
    void logstashNodeReportsMissingTruststoreConsistently() {
        LogstashNode node = new LogstashNode();
        node.setHost("ssl://127.0.0.1:5044");
        node.setTruststorePath(certDir.resolve("missing.jks").toString());

        assertThatThrownBy(() -> StorageSslUtils.loadTruststore(node))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Truststore file not found");
    }

    private static void assertLogstashTlsDelivery(Path cursorFile, String truststorePath, String password)
            throws Exception {
        try (SSLServerSocket serverSocket = (SSLServerSocket) serverSslContext.getServerSocketFactory()
                .createServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))) {
            AtomicReference<String> receivedLine = new AtomicReference<>();
            CompletableFuture<Void> serverRead = CompletableFuture.runAsync(() -> {
                try (SSLSocket client = (SSLSocket) serverSocket.accept();
                     BufferedReader reader = new BufferedReader(
                             new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))) {
                    receivedLine.set(reader.readLine());
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });

            LogstashNode node = new LogstashNode();
            // Intentionally without ssl:// prefix: truststorePath alone must enable TLS
            node.setHost("127.0.0.1:" + serverSocket.getLocalPort());
            node.setTruststorePath(truststorePath);
            node.setTruststorePassword(password);
            node.setConnectTimeout(TIMEOUT);
            node.setSocketTimeout(TIMEOUT);

            LogstashStorageSettings settings = new LogstashStorageSettings();
            settings.setMaximumRetries(0);
            settings.getNodes().add(node);

            try (LogstashStorage storage = new LogstashStorage(settings, cursorFile)) {
                storage.writeEventLogDataAsync(List.of(TestDataGenerator.createMinimal())).get(5, TimeUnit.SECONDS);
            }
            serverRead.get(5, TimeUnit.SECONDS);
            assertThat(receivedLine.get()).isNotBlank().startsWith("{");
        }
    }
}
