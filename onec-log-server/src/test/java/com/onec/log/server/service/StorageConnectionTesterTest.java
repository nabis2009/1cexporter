package com.onec.log.server.service;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import com.onec.log.server.dto.StorageDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("StorageConnectionTester")
class StorageConnectionTesterTest {

    private static final String UNREACHABLE_URL = "http://nonexistent:9200";
    private static final String UNREACHABLE_VICTORIALOGS_URL = "http://nonexistent:9428";

    private StorageConnectionTester tester;

    @BeforeEach
    void setUp() {
        tester = new StorageConnectionTester(5);
    }

    @Nested
    @DisplayName("test() routing")
    class TestRouting {

        @Test
        @DisplayName("should return ERROR for loki type when server unavailable")
        void shouldReturnErrorForLokiWhenUnavailable() {
            StorageDto dto = StorageDto.builder().type("loki").name("loki-test").url("http://localhost:3100").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
            assertThat(result.lastError()).isNotNull();
        }

        @Test
        @DisplayName("should return ERROR for alloy type when server unavailable")
        void shouldReturnErrorForAlloyWhenUnavailable() {
            StorageDto dto = StorageDto.builder().type("alloy").name("alloy-test").url("http://localhost:4318").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
        }

        @Test
        @DisplayName("should return ERROR for unknown storage type")
        void shouldReturnErrorForUnknownType() {
            StorageDto dto = StorageDto.builder().type("kafka").name("kafka-test").url("http://localhost:9092").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
            assertThat(result.lastError()).contains("Unknown storage type");
        }

        @Test
        @DisplayName("should return ERROR for null type")
        void shouldReturnErrorForNullType() {
            StorageDto dto = StorageDto.builder().type(null).name("null-test").url("http://localhost").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
            assertThat(result.lastError()).contains("Unknown storage type");
        }

        @Test
        @DisplayName("should return ERROR via test() when Elasticsearch URL is unreachable")
        void shouldReturnErrorViaTestWhenElasticsearchUnreachable() {
            StorageDto dto = StorageDto.builder()
                    .type("elasticsearch").name("es").url(UNREACHABLE_URL).build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
        }

        @Test
        @DisplayName("should return ERROR via test() when OpenSearch URL is unreachable")
        void shouldReturnErrorViaTestWhenOpenSearchUnreachable() {
            StorageDto dto = StorageDto.builder()
                    .type("opensearch").name("os").url(UNREACHABLE_URL).build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
        }

        @Test
        @DisplayName("should use exception class name when message is null")
        void shouldUseClassNameWhenMessageIsNull() {
            StorageDto dto = StorageDto.builder()
                    .type("clickhouse").name("ch")
                    .url("jdbc:clickhouse://localhost:0/default")
                    .build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
            assertThat(result.lastError()).isNotNull().isNotEmpty();
        }

        @Test
        @DisplayName("should handle type case-insensitively")
        void shouldHandleTypeCaseInsensitively() {
            StorageDto dto = StorageDto.builder().type("LOKI").name("loki-upper").url("http://localhost:3100").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
            assertThat(result.lastError()).isNotNull();
        }
    }

    @Nested
    @DisplayName("testClickHouseConnection()")
    class TestClickHouseConnection {

        @Test
        @DisplayName("should throw when URL is null")
        void shouldThrowWhenUrlIsNull() {
            StorageDto dto = StorageDto.builder().type("clickhouse").name("ch").url(null).build();

            assertThatThrownBy(() -> tester.testClickHouseConnection(dto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("ClickHouse URL is not specified");
        }

        @Test
        @DisplayName("should throw when URL is blank")
        void shouldThrowWhenUrlIsBlank() {
            StorageDto dto = StorageDto.builder().type("clickhouse").name("ch").url("  ").build();

            assertThatThrownBy(() -> tester.testClickHouseConnection(dto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("ClickHouse URL is not specified");
        }

        @Test
        @DisplayName("should throw when URL does not start with a supported JDBC prefix")
        void shouldThrowWhenUrlHasWrongPrefix() {
            StorageDto dto = StorageDto.builder().type("clickhouse").name("ch").url("http://localhost:8123").build();

            assertThatThrownBy(() -> tester.testClickHouseConnection(dto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must start with jdbc:clickhouse://");
        }

        @Test
        @DisplayName("should throw when URL has missing host")
        void shouldThrowWhenUrlHasMissingHost() {
            StorageDto dto = StorageDto.builder().type("clickhouse").name("ch").url("jdbc:clickhouse://:8123/db").build();

            assertThatThrownBy(() -> tester.testClickHouseConnection(dto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Invalid ClickHouse URL");
        }

        @Test
        @DisplayName("should throw when truststorePath does not exist")
        void shouldThrowWhenTruststorePathNotFound() {
            StorageDto dto = StorageDto.builder()
                    .type("clickhouse").name("ch")
                    .url("jdbc:clickhouse://localhost:8443/db")
                    .sslEnabled(true)
                    .truststorePath("/nonexistent/truststore.jks")
                    .build();

            assertThatThrownBy(() -> tester.testClickHouseConnection(dto))
                    .isInstanceOf(java.io.IOException.class)
                    .hasMessageContaining("Truststore file not found");
        }

        @Test
        @DisplayName("should return ERROR via test() when ClickHouse URL is invalid")
        void shouldReturnErrorViaTestWhenUrlInvalid() {
            StorageDto dto = StorageDto.builder().type("clickhouse").name("ch").url("not-a-jdbc-url").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
            assertThat(result.lastError()).isNotNull();
        }
    }

    @Nested
    @DisplayName("buildClickHouseHttpUrl()")
    class BuildClickHouseHttpUrl {

        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "should build HTTP URL for plain connection,            jdbc:clickhouse://localhost:8123/mydb,                      http://localhost:8123",
                "should build HTTPS URL for jdbc:ch:https:// prefix,    jdbc:ch:https://localhost:8443/mydb,                        https://localhost:8443",
                "should build HTTP URL for jdbc:ch:// prefix,           jdbc:ch://localhost:8123/mydb,                              http://localhost:8123",
                "should build HTTPS URL for jdbc:clickhouse:https:// prefix, jdbc:clickhouse:https://localhost:8443/mydb,           https://localhost:8443",
                "should strip database and query params from URL,       jdbc:clickhouse://myhost:8123/testdb?socket_timeout=5000,   http://myhost:8123",
                "should handle URL without database,                    jdbc:clickhouse://myhost:8123,                              http://myhost:8123"
        })
        void shouldBuildHttpUrlFromJdbcUrl(String description, String jdbcUrl, String expectedUrl) {
            StorageDto dto = StorageDto.builder().build();

            String result = StorageConnectionTester.buildClickHouseHttpUrl(jdbcUrl, dto);

            assertThat(result).isEqualTo(expectedUrl);
        }

        static Stream<Arguments> sslFlagCombinations() {
            return Stream.of(
                    Arguments.of("sslInsecure=true",
                            StorageDto.builder().sslInsecure(true).build()),
                    Arguments.of("truststorePath set",
                            StorageDto.builder().truststorePath("/path/to/truststore.jks").build()),
                    Arguments.of("sslEnabled=true",
                            StorageDto.builder().sslEnabled(true).build())
            );
        }

        @ParameterizedTest(name = "should build HTTPS URL when {0}")
        @MethodSource("sslFlagCombinations")
        void shouldBuildHttpsUrlWhenSslFlagSet(String description, StorageDto dto) {
            String result = StorageConnectionTester.buildClickHouseHttpUrl(
                    "jdbc:clickhouse://localhost:8443/mydb", dto);

            assertThat(result).isEqualTo("https://localhost:8443");
        }
    }

    @Nested
    @DisplayName("testLogstashConnection()")
    class TestLogstashConnection {

        @Test
        @DisplayName("should throw when host is blank")
        void shouldThrowWhenHostIsBlank() {
            StorageDto dto = StorageDto.builder().type("logstash").name("ls").url("  ").build();

            assertThatThrownBy(() -> tester.testLogstashConnection(dto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Logstash host is not specified");
        }

        @Test
        @DisplayName("should return ERROR via test() when Logstash URL is blank")
        void shouldReturnErrorViaTestWhenUrlBlank() {
            StorageDto dto = StorageDto.builder().type("logstash").name("ls").url("").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
        }
    }

    @Nested
    @DisplayName("buildLogstashNode()")
    class BuildLogstashNode {

        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "should set host from dto URL stripping http scheme,  http://logstash.example.com:5044,  logstash.example.com:5044",
                "should set host from dto URL stripping https scheme, https://logstash.example.com:5044, logstash.example.com:5044",
                "should set host as-is when no scheme,                logstash.example.com:5044,         logstash.example.com:5044"
        })
        void shouldSetHostFromDtoUrl(String description, String url, String expectedHost) {
            StorageDto dto = StorageDto.builder()
                    .url(url)
                    .build();

            LogstashNode node = StorageConnectionTester.buildLogstashNode(dto);

            assertThat(node.getHost()).isEqualTo(expectedHost);
        }
    }

    @Nested
    @DisplayName("testVictoriaLogsConnection()")
    class TestVictoriaLogsConnection {

        @Test
        @DisplayName("should throw when URL is null")
        void shouldThrowWhenUrlIsNull() {
            StorageDto dto = StorageDto.builder().type("victorialogs").name("vl").url(null).build();

            assertThatThrownBy(() -> tester.testVictoriaLogsConnection(dto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("VictoriaLogs URL is not specified");
        }

        @Test
        @DisplayName("should throw when URL is blank")
        void shouldThrowWhenUrlIsBlank() {
            StorageDto dto = StorageDto.builder().type("victorialogs").name("vl").url("  ").build();

            assertThatThrownBy(() -> tester.testVictoriaLogsConnection(dto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("VictoriaLogs URL is not specified");
        }

        @Test
        @DisplayName("should return ERROR via test() when VictoriaLogs URL is unreachable")
        void shouldReturnErrorViaTestWhenUrlUnreachable() {
            StorageDto dto = StorageDto.builder()
                    .type("victorialogs").name("vl").url(UNREACHABLE_VICTORIALOGS_URL).build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
        }

        @Test
        @DisplayName("should return ERROR via test() when VictoriaLogs URL is blank")
        void shouldReturnErrorViaTestWhenUrlBlank() {
            StorageDto dto = StorageDto.builder().type("victorialogs").name("vl").url("").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
        }

        @Test
        @DisplayName("should return ERROR via test() when VictoriaLogs URL is invalid")
        void shouldReturnErrorViaTestWhenUrlInvalid() {
            StorageDto dto = StorageDto.builder()
                    .type("victorialogs").name("vl").url("not a valid url").build();

            ConnectionResult result = tester.test(dto);

            assertThat(result.status()).isEqualTo("ERROR");
        }
    }

    @Nested
    @DisplayName("buildVictoriaLogsNode()")
    class BuildVictoriaLogsNode {

        @Test
        @DisplayName("should set BEARER auth when bearerToken is provided")
        void shouldSetBearerAuthWhenBearerTokenProvided() {
            StorageDto dto = StorageDto.builder()
                    .url("http://localhost:9428")
                    .bearerToken("my-token")
                    .build();

            VictoriaLogsNode node = StorageConnectionTester.buildVictoriaLogsNode(dto);

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
            assertThat(node.getBearerToken()).isEqualTo("my-token");
        }

        @Test
        @DisplayName("should set BASIC auth when username is provided")
        void shouldSetBasicAuthWhenUsernameProvided() {
            StorageDto dto = StorageDto.builder()
                    .url("http://localhost:9428")
                    .username("admin")
                    .password("secret")
                    .build();

            VictoriaLogsNode node = StorageConnectionTester.buildVictoriaLogsNode(dto);

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BASIC);
            assertThat(node.getUserName()).isEqualTo("admin");
            assertThat(node.getPassword()).isEqualTo("secret");
        }

        @Test
        @DisplayName("should set NONE auth when no credentials provided")
        void shouldSetNoneAuthWhenNoCredentials() {
            StorageDto dto = StorageDto.builder()
                    .url("http://localhost:9428")
                    .build();

            VictoriaLogsNode node = StorageConnectionTester.buildVictoriaLogsNode(dto);

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.NONE);
        }

        @Test
        @DisplayName("should prefer BEARER over BASIC when both provided")
        void shouldPreferBearerOverBasic() {
            StorageDto dto = StorageDto.builder()
                    .url("http://localhost:9428")
                    .bearerToken("my-token")
                    .username("admin")
                    .password("secret")
                    .build();

            VictoriaLogsNode node = StorageConnectionTester.buildVictoriaLogsNode(dto);

            assertThat(node.getAuthenticationType()).isEqualTo(AuthenticationType.BEARER);
        }

        @Test
        @DisplayName("should set host from dto URL")
        void shouldSetHostFromDtoUrl() {
            StorageDto dto = StorageDto.builder()
                    .url("https://victorialogs.example.com:9428")
                    .build();

            VictoriaLogsNode node = StorageConnectionTester.buildVictoriaLogsNode(dto);

            assertThat(node.getHost()).isEqualTo("https://victorialogs.example.com:9428");
        }

        @Test
        @DisplayName("should set sslVerificationEnabled from sslInsecure flag")
        void shouldSetSslVerificationFromSslInsecure() {
            StorageDto dto = StorageDto.builder()
                    .url("https://localhost:9428")
                    .sslInsecure(true)
                    .build();

            VictoriaLogsNode node = StorageConnectionTester.buildVictoriaLogsNode(dto);

            assertThat(node.isSslVerificationEnabled()).isFalse();
        }

        @Test
        @DisplayName("should enable SSL verification when sslInsecure is false")
        void shouldEnableSslVerificationWhenNotInsecure() {
            StorageDto dto = StorageDto.builder()
                    .url("https://localhost:9428")
                    .sslInsecure(false)
                    .build();

            VictoriaLogsNode node = StorageConnectionTester.buildVictoriaLogsNode(dto);

            assertThat(node.isSslVerificationEnabled()).isTrue();
        }
    }
}
