package com.onec.log.exporter.victorialogs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class VictoriaLogsPayloadBuilderTest {

    private static final JsonMapper MAPPER = ObjectMapperFactory.createDefault();

    @Test
    void buildPayload_nullItems_throwsNpe() {
        assertThatNullPointerException()
                .isThrownBy(() -> VictoriaLogsPayloadBuilder.buildPayload(null, "db"))
                .withMessageContaining("items must not be null");
    }

    @Test
    void buildPayload_emptyList_returnsEmptyArray() {
        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(), "testdb");
        assertThat(payload).isEmpty();
    }

    @Test
    void buildPayload_singleItem_correctNdjsonStructure() throws Exception {
        var item = TestDataGenerator.builder()
                .id(42L)
                .severity(Severity.ERROR)
                .application("1CV8")
                .user("Admin")
                .userUuid("user-uuid-123")
                .computer("SRV01")
                .server("app-server")
                .metadata("Catalog.Items")
                .metadataUuid("meta-uuid-456")
                .event("Data.Write")
                .session(100L)
                .connection(200L)
                .transactionStatus(TransactionStatus.COMMITTED)
                .comment("test comment")
                .data("some data")
                .dataPresentation("data pres")
                .transactionNumber(999L)
                .transactionDateTime(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                .mainPort(1540)
                .addPort(1541)
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item), "mydb");
        String payloadStr = new String(payload, StandardCharsets.UTF_8);

        // NDJSON: each line is a JSON object, ends with \n
        String[] lines = payloadStr.split("\n");
        assertThat(lines).hasSize(1);

        var jsonLine = MAPPER.readTree(lines[0]);
        assertThat(jsonLine.get("_time").stringValue()).isNotEmpty();
        assertThat(jsonLine.get("_msg").stringValue()).isEqualTo("test comment");
        assertThat(jsonLine.get("database").stringValue()).isEqualTo("mydb");
        assertThat(jsonLine.get("severity").stringValue()).isEqualTo("Ошибка");
        assertThat(jsonLine.get("application").stringValue()).isEqualTo("1CV8");
        assertThat(jsonLine.get("id").asLong()).isEqualTo(42L);
        assertThat(jsonLine.get("event").stringValue()).isEqualTo("Data.Write");
        assertThat(jsonLine.get("user").stringValue()).isEqualTo("Admin");
        assertThat(jsonLine.get("userUuid").stringValue()).isEqualTo("user-uuid-123");
        assertThat(jsonLine.get("computer").stringValue()).isEqualTo("SRV01");
        assertThat(jsonLine.get("server").stringValue()).isEqualTo("app-server");
        assertThat(jsonLine.get("metadata").stringValue()).isEqualTo("Catalog.Items");
        assertThat(jsonLine.get("metadataUuid").stringValue()).isEqualTo("meta-uuid-456");
        assertThat(jsonLine.get("comment").stringValue()).isEqualTo("test comment");
        assertThat(jsonLine.get("data").stringValue()).isEqualTo("some data");
        assertThat(jsonLine.get("dataPresentation").stringValue()).isEqualTo("data pres");
        assertThat(jsonLine.get("session").asLong()).isEqualTo(100L);
        assertThat(jsonLine.get("connection").asLong()).isEqualTo(200L);
        assertThat(jsonLine.get("mainPort").asInt()).isEqualTo(1540);
        assertThat(jsonLine.get("addPort").asInt()).isEqualTo(1541);
        assertThat(jsonLine.get("transactionNumber").asLong()).isEqualTo(999L);
        assertThat(jsonLine.get("transactionStatus").stringValue()).isEqualTo("Зафиксирована");
        assertThat(jsonLine.get("transactionDateTime").stringValue()).isEqualTo("2024-01-15T10:00");
    }

    @Test
    void buildPayload_multipleItems_multipleLines() throws Exception {
        var item1 = TestDataGenerator.builder()
                .id(1L)
                .severity(Severity.INFORMATION)
                .application("1CV8")
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                .build();
        var item2 = TestDataGenerator.builder()
                .id(2L)
                .severity(Severity.ERROR)
                .application("Designer")
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 1, 0))
                .build();

        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item1, item2), "db");
        String payloadStr = new String(payload, StandardCharsets.UTF_8);

        String[] lines = payloadStr.split("\n");
        assertThat(lines).hasSize(2);

        var line1 = MAPPER.readTree(lines[0]);
        var line2 = MAPPER.readTree(lines[1]);
        assertThat(line1.get("id").asLong()).isEqualTo(1L);
        assertThat(line2.get("id").asLong()).isEqualTo(2L);
    }

    static Stream<Arguments> messagePreferenceProvider() {
        return Stream.of(
                Arguments.of("my comment", "my presentation", "my data", "my comment"),
                Arguments.of("", "my presentation", "my data", "my presentation"),
                Arguments.of("", "", "my data", "my data"),
                Arguments.of("", "", "", "")
        );
    }

    @ParameterizedTest
    @MethodSource("messagePreferenceProvider")
    void buildPayload_messagePreference(String comment, String dataPresentation,
                                        String data, String expectedMsg) throws Exception {
        var item = TestDataGenerator.builder()
                .comment(comment)
                .dataPresentation(dataPresentation)
                .data(data)
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item), "db");
        var jsonLine = MAPPER.readTree(new String(payload, StandardCharsets.UTF_8).split("\n")[0]);

        assertThat(jsonLine.get("_msg").stringValue()).isEqualTo(expectedMsg);
    }

    static Stream<Arguments> unknownFallbackProvider() {
        return Stream.of(
                Arguments.of(null, "TestApp", "database", "null database name"),
                Arguments.of("", "TestApp", "database", "empty database name"),
                Arguments.of("db", "", "application", "empty application")
        );
    }

    @ParameterizedTest(name = "{3}")
    @MethodSource("unknownFallbackProvider")
    void buildPayload_nullOrEmptyField_usesUnknown(String databaseName, String application,
                                                    String fieldToCheck, String scenario) throws Exception {
        var item = TestDataGenerator.builder()
                .application(application)
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item), databaseName);
        var jsonLine = MAPPER.readTree(new String(payload, StandardCharsets.UTF_8).split("\n")[0]);

        assertThat(jsonLine.get(fieldToCheck).stringValue()).isEqualTo("unknown");
    }

    @Test
    void buildPayload_nullFields_omittedFromJson() throws Exception {
        var item = TestDataGenerator.builder()
                .event(null)
                .user(null)
                .userUuid(null)
                .computer(null)
                .server(null)
                .metadata(null)
                .metadataUuid(null)
                .comment(null)
                .data(null)
                .dataPresentation(null)
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item), "db");
        var jsonLine = MAPPER.readTree(new String(payload, StandardCharsets.UTF_8).split("\n")[0]);

        assertThat(jsonLine.has("event")).isFalse();
        assertThat(jsonLine.has("user")).isFalse();
        assertThat(jsonLine.has("userUuid")).isFalse();
        assertThat(jsonLine.has("computer")).isFalse();
        assertThat(jsonLine.has("server")).isFalse();
        assertThat(jsonLine.has("metadata")).isFalse();
        assertThat(jsonLine.has("metadataUuid")).isFalse();
        assertThat(jsonLine.has("comment")).isFalse();
        assertThat(jsonLine.has("data")).isFalse();
        assertThat(jsonLine.has("dataPresentation")).isFalse();

        // _msg should be empty when all text fields are null
        assertThat(jsonLine.get("_msg").stringValue()).isEmpty();

        // Non-nullable fields should still be present
        assertThat(jsonLine.has("_time")).isTrue();
        assertThat(jsonLine.has("_msg")).isTrue();
        assertThat(jsonLine.has("database")).isTrue();
        assertThat(jsonLine.has("id")).isTrue();
        assertThat(jsonLine.has("session")).isTrue();
        assertThat(jsonLine.has("connection")).isTrue();
    }

    @Test
    void buildPayload_timestampFormat_iso8601UTC() throws Exception {
        var dateTime = LocalDateTime.of(2024, 1, 15, 10, 30, 45);
        var item = TestDataGenerator.builder()
                .dateTime(dateTime)
                .build();

        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item), "db");
        var jsonLine = MAPPER.readTree(new String(payload, StandardCharsets.UTF_8).split("\n")[0]);

        assertThat(jsonLine.get("_time").stringValue()).isEqualTo("2024-01-15T10:30:45Z");
    }

    @Test
    void buildPayload_specialCharactersInFields_handledCorrectly() throws Exception {
        var item = TestDataGenerator.builder()
                .comment("Line1\nLine2 with \"quotes\" and \\backslash")
                .data("<xml attr=\"val\">&amp;</xml>")
                .dataPresentation("\u0414\u0430\u043d\u043d\u044b\u0435: \u043a\u0438\u0440\u0438\u043b\u043b\u0438\u0446\u0430")
                .user("\u0410\u0434\u043c\u0438\u043d\u0438\u0441\u0442\u0440\u0430\u0442\u043e\u0440")
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item), "\u0442\u0435\u0441\u0442\u043e\u0432\u0430\u044f-\u0431\u0434");
        var jsonLine = MAPPER.readTree(new String(payload, StandardCharsets.UTF_8).split("\n")[0]);

        assertThat(jsonLine.get("comment").stringValue()).isEqualTo("Line1\nLine2 with \"quotes\" and \\backslash");
        assertThat(jsonLine.get("data").stringValue()).isEqualTo("<xml attr=\"val\">&amp;</xml>");
        assertThat(jsonLine.get("dataPresentation").stringValue()).isEqualTo("\u0414\u0430\u043d\u043d\u044b\u0435: \u043a\u0438\u0440\u0438\u043b\u043b\u0438\u0446\u0430");
        assertThat(jsonLine.get("user").stringValue()).isEqualTo("\u0410\u0434\u043c\u0438\u043d\u0438\u0441\u0442\u0440\u0430\u0442\u043e\u0440");
        assertThat(jsonLine.get("database").stringValue()).isEqualTo("\u0442\u0435\u0441\u0442\u043e\u0432\u0430\u044f-\u0431\u0434");
    }

    // --- GZIP compression tests ---

    @Test
    void compressGzip_nullInput_throwsNpe() {
        assertThatNullPointerException()
                .isThrownBy(() -> VictoriaLogsPayloadBuilder.compressGzip(null))
                .withMessageContaining("data must not be null");
    }

    @Test
    void compressGzip_emptyInput_producesValidGzip() throws Exception {
        byte[] compressed = VictoriaLogsPayloadBuilder.compressGzip(new byte[0]);

        byte[] decompressed;
        try (var gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            decompressed = gis.readAllBytes();
        }

        assertThat(decompressed).isEmpty();
    }

    @Test
    void compressGzip_roundTrip_dataPreserved() throws Exception {
        byte[] original = "{\"_time\":\"2024-01-01T00:00:00Z\",\"_msg\":\"test\"}".getBytes(StandardCharsets.UTF_8);

        byte[] compressed = VictoriaLogsPayloadBuilder.compressGzip(original);

        byte[] decompressed;
        try (var gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            decompressed = gis.readAllBytes();
        }

        assertThat(decompressed).isEqualTo(original);
    }

    @Test
    void compressGzip_producesValidGzipMagicBytes() {
        var item = TestDataGenerator.builder().build();
        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item), "db");

        byte[] compressed = VictoriaLogsPayloadBuilder.compressGzip(payload);

        assertThat(compressed[0]).isEqualTo((byte) 0x1f);
        assertThat(compressed[1]).isEqualTo((byte) 0x8b);
    }

    @Test
    void compressGzip_reducesSize() {
        var item = TestDataGenerator.builder()
                .comment("A".repeat(1000))
                .data("B".repeat(1000))
                .build();
        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item), "db");

        byte[] compressed = VictoriaLogsPayloadBuilder.compressGzip(payload);

        assertThat(compressed).hasSizeLessThan(payload.length);
    }

    @Test
    void buildAndCompress_integration() throws Exception {
        var item1 = TestDataGenerator.builder()
                .id(1L)
                .severity(Severity.ERROR)
                .application("1CV8")
                .user("Admin")
                .dateTime(LocalDateTime.of(2024, 6, 1, 12, 0, 0))
                .comment("Integration test")
                .build();
        var item2 = TestDataGenerator.builder()
                .id(2L)
                .severity(Severity.WARNING)
                .application("Designer")
                .user("Developer")
                .dateTime(LocalDateTime.of(2024, 6, 1, 12, 5, 0))
                .build();

        byte[] payload = VictoriaLogsPayloadBuilder.buildPayload(List.of(item1, item2), "proddb");
        byte[] compressed = VictoriaLogsPayloadBuilder.compressGzip(payload);

        byte[] decompressed;
        try (var gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            decompressed = gis.readAllBytes();
        }

        String[] lines = new String(decompressed, StandardCharsets.UTF_8).split("\n");
        assertThat(lines).hasSize(2);

        boolean foundItem1 = false;
        boolean foundItem2 = false;
        for (String line : lines) {
            JsonNode jsonLine = MAPPER.readTree(line);
            assertThat(jsonLine.has("_time")).isTrue();
            assertThat(jsonLine.has("_msg")).isTrue();
            assertThat(jsonLine.get("database").stringValue()).isEqualTo("proddb");

            long id = jsonLine.get("id").asLong();
            if (id == 1L) foundItem1 = true;
            if (id == 2L) foundItem2 = true;
        }
        assertThat(foundItem1).isTrue();
        assertThat(foundItem2).isTrue();
    }
}
