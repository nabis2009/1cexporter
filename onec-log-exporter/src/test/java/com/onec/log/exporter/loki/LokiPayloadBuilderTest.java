package com.onec.log.exporter.loki;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.Test;
import org.xerial.snappy.Snappy;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class LokiPayloadBuilderTest {

    private static final JsonMapper MAPPER = ObjectMapperFactory.createDefault();

    @Test
    void compressSnappy_nullInput_throwsNpe() {
        assertThatNullPointerException()
                .isThrownBy(() -> LokiPayloadBuilder.compressSnappy(null))
                .withMessageContaining("data must not be null");
    }

    @Test
    void buildPushPayload_nullItems_throwsNpe() {
        assertThatNullPointerException()
                .isThrownBy(() -> LokiPayloadBuilder.buildPushPayload(null, "db"))
                .withMessageContaining("items must not be null");
    }

    @Test
    void buildPushPayload_emptyList_returnsEmptyStreams() throws Exception {
        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(), "testdb");

        var root = MAPPER.readTree(payload);
        assertThat(root.has("streams")).isTrue();
        assertThat(root.get("streams")).isEmpty();
    }

    @Test
    void buildPushPayload_singleItem_correctLabelsAndLogLine() throws Exception {
        var item = createFullItem();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "mydb");
        var root = MAPPER.readTree(payload);

        var streams = root.get("streams");
        assertThat(streams).hasSize(1);

        var stream = streams.get(0);
        var labels = stream.get("stream");
        assertThat(labels.get("job").stringValue()).isEqualTo("1c-eventlog");
        assertThat(labels.get("database").stringValue()).isEqualTo("mydb");
        assertThat(labels.get("severity").stringValue()).isEqualTo("Ошибка");
        assertThat(labels.get("application").stringValue()).isEqualTo("1CV8");

        var values = stream.get("values");
        assertThat(values).hasSize(1);

        var entry = values.get(0);
        assertThat(entry).hasSize(3);
        assertThat(entry.get(0).stringValue()).isNotEmpty();

        var logLine = MAPPER.readTree(entry.get(1).stringValue());
        assertThat(logLine.get("id").asLong()).isEqualTo(42L);
        assertThat(logLine.get("comment").stringValue()).isEqualTo("test comment");
        assertThat(logLine.get("data").stringValue()).isEqualTo("some data");
        assertThat(logLine.get("dataPresentation").stringValue()).isEqualTo("data pres");
        assertThat(logLine.get("transactionNumber").asLong()).isEqualTo(999L);
        assertThat(logLine.get("transactionDateTime").stringValue()).isEqualTo("2024-01-15T10:00");
        assertThat(logLine.get("mainPort").asInt()).isEqualTo(1540);
        assertThat(logLine.get("addPort").asInt()).isEqualTo(1541);
    }

    @Test
    void buildPushPayload_singleItem_correctStructuredMetadata() throws Exception {
        var item = createFullItem();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "mydb");
        var root = MAPPER.readTree(payload);

        var metadata = root.get("streams").get(0).get("values").get(0).get(2);
        assertThat(metadata.get("event").stringValue()).isEqualTo("Data.Write");
        assertThat(metadata.get("user").stringValue()).isEqualTo("Admin");
        assertThat(metadata.get("userUuid").stringValue()).isEqualTo("user-uuid-123");
        assertThat(metadata.get("computer").stringValue()).isEqualTo("SRV01");
        assertThat(metadata.get("server").stringValue()).isEqualTo("app-server");
        assertThat(metadata.get("metadata").stringValue()).isEqualTo("Catalog.Items");
        assertThat(metadata.get("metadataUuid").stringValue()).isEqualTo("meta-uuid-456");
        assertThat(metadata.get("session").stringValue()).isEqualTo("100");
        assertThat(metadata.get("connection").stringValue()).isEqualTo("200");
        assertThat(metadata.get("transactionStatus").stringValue()).isEqualTo("Зафиксирована");
    }

    private static EventLogItem createFullItem() {
        return TestDataGenerator.builder()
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
    }

    @Test
    void buildPushPayload_sameLabelSet_singleStream() throws Exception {
        var item1 = TestDataGenerator.builder()
                .severity(Severity.INFORMATION)
                .application("1CV8")
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                .build();
        var item2 = TestDataGenerator.builder()
                .severity(Severity.INFORMATION)
                .application("1CV8")
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 1, 0))
                .build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item1, item2), "db");
        var root = MAPPER.readTree(payload);

        assertThat(root.get("streams")).hasSize(1);
        assertThat(root.get("streams").get(0).get("values")).hasSize(2);
    }

    @Test
    void buildPushPayload_differentLabelSets_multipleStreams() throws Exception {
        var item1 = TestDataGenerator.builder()
                .severity(Severity.ERROR)
                .application("1CV8")
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                .build();
        var item2 = TestDataGenerator.builder()
                .severity(Severity.INFORMATION)
                .application("Designer")
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 1, 0))
                .build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item1, item2), "db");
        var root = MAPPER.readTree(payload);

        assertThat(root.get("streams")).hasSize(2);
    }

    @Test
    void buildPushPayload_sortsTimestampsWithinStream() throws Exception {
        var later = TestDataGenerator.builder()
                .severity(Severity.INFORMATION)
                .application("1CV8")
                .dateTime(LocalDateTime.of(2024, 1, 15, 12, 0, 0))
                .build();
        var earlier = TestDataGenerator.builder()
                .severity(Severity.INFORMATION)
                .application("1CV8")
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                .build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(later, earlier), "db");
        var root = MAPPER.readTree(payload);

        var values = root.get("streams").get(0).get("values");
        long ts0 = Long.parseLong(values.get(0).get(0).stringValue());
        long ts1 = Long.parseLong(values.get(1).get(0).stringValue());
        assertThat(ts0).isLessThan(ts1);
    }


    @Test
    void buildPushPayload_nullDatabaseName_usesUnknown() throws Exception {
        var item = TestDataGenerator.builder().build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), null);
        var root = MAPPER.readTree(payload);

        var database = root.get("streams").get(0).get("stream").get("database").stringValue();
        assertThat(database).isEqualTo("unknown");
    }

    @Test
    void buildPushPayload_nullMetadataFields_omittedFromStructuredMetadata() throws Exception {
        var item = TestDataGenerator.builder()
                .application("App")
                .severity(Severity.INFORMATION)
                .transactionStatus(TransactionStatus.COMMITTED)
                .event(null)
                .user(null)
                .userUuid(null)
                .computer(null)
                .server(null)
                .metadata(null)
                .metadataUuid(null)
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "db");
        var root = MAPPER.readTree(payload);

        var metadata = root.get("streams").get(0).get("values").get(0).get(2);
        assertThat(metadata.has("event")).isFalse();
        assertThat(metadata.has("user")).isFalse();
        assertThat(metadata.has("userUuid")).isFalse();
        assertThat(metadata.has("computer")).isFalse();
        assertThat(metadata.has("server")).isFalse();
        assertThat(metadata.has("metadata")).isFalse();
        assertThat(metadata.has("metadataUuid")).isFalse();
        assertThat(metadata.has("session")).isTrue();
        assertThat(metadata.has("connection")).isTrue();
        assertThat(metadata.has("transactionStatus")).isTrue();
    }

    @Test
    void buildPushPayload_timestampConversion_correctNanoseconds() throws Exception {
        var dateTime = LocalDateTime.of(2024, 1, 15, 10, 30, 0, 123_456_789);
        var item = TestDataGenerator.builder()
                .dateTime(dateTime)
                .build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "db");
        var root = MAPPER.readTree(payload);

        var tsNanos = root.get("streams").get(0).get("values").get(0).get(0).stringValue();
        long epochSecond = dateTime.toEpochSecond(java.time.ZoneOffset.UTC);
        String expected = String.valueOf(epochSecond * 1_000_000_000L + dateTime.getNano());
        assertThat(tsNanos).isEqualTo(expected);
    }

    @Test
    void compressSnappy_roundTrip_dataPreserved() throws Exception {
        byte[] original = "{\"streams\":[{\"stream\":{\"job\":\"test\"},\"values\":[[\"1\",\"hello\"]]}]}".getBytes();

        byte[] compressed = LokiPayloadBuilder.compressSnappy(original);
        byte[] decompressed = Snappy.uncompress(compressed);

        assertThat(decompressed).isEqualTo(original);
    }

    @Test
    void compressSnappy_reducesSize() {
        var item = TestDataGenerator.builder()
                .comment("A".repeat(1000))
                .data("B".repeat(1000))
                .build();
        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "db");

        byte[] compressed = LokiPayloadBuilder.compressSnappy(payload);

        assertThat(compressed).hasSizeLessThan(payload.length);
    }

    @Test
    void buildPushPayload_logLine_doesNotContainLabelOrMetadataFields() throws Exception {
        var item = TestDataGenerator.builder()
                .id(1L)
                .severity(Severity.ERROR)
                .application("1CV8")
                .user("Admin")
                .userUuid("user-uuid")
                .computer("SRV01")
                .server("app-server")
                .metadata("Catalog.Items")
                .metadataUuid("meta-uuid")
                .event("Data.Write")
                .session(100L)
                .connection(200L)
                .transactionStatus(TransactionStatus.COMMITTED)
                .comment("test")
                .data("data")
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "mydb");
        var root = MAPPER.readTree(payload);
        var logLine = MAPPER.readTree(root.get("streams").get(0).get("values").get(0).get(1).stringValue());

        assertThat(logLine.has("severity")).isFalse();
        assertThat(logLine.has("application")).isFalse();
        assertThat(logLine.has("database")).isFalse();
        assertThat(logLine.has("job")).isFalse();

        assertThat(logLine.has("event")).isFalse();
        assertThat(logLine.has("user")).isFalse();
        assertThat(logLine.has("userUuid")).isFalse();
        assertThat(logLine.has("computer")).isFalse();
        assertThat(logLine.has("server")).isFalse();
        assertThat(logLine.has("metadata")).isFalse();
        assertThat(logLine.has("metadataUuid")).isFalse();
        assertThat(logLine.has("session")).isFalse();
        assertThat(logLine.has("connection")).isFalse();
        assertThat(logLine.has("transactionStatus")).isFalse();
    }

    @Test
    void buildPushPayload_specialCharactersInFields_handledCorrectly() throws Exception {
        var item = TestDataGenerator.builder()
                .comment("Line1\nLine2 with \"quotes\" and \\backslash")
                .data("<xml attr=\"val\">&amp;</xml>")
                .dataPresentation("\u0414\u0430\u043d\u043d\u044b\u0435: \u043a\u0438\u0440\u0438\u043b\u043b\u0438\u0446\u0430")
                .user("\u0410\u0434\u043c\u0438\u043d\u0438\u0441\u0442\u0440\u0430\u0442\u043e\u0440")
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "\u0442\u0435\u0441\u0442\u043e\u0432\u0430\u044f-\u0431\u0434");
        var root = MAPPER.readTree(payload);

        var stream = root.get("streams").get(0);
        var logLine = MAPPER.readTree(stream.get("values").get(0).get(1).stringValue());

        assertThat(logLine.get("comment").stringValue()).isEqualTo("Line1\nLine2 with \"quotes\" and \\backslash");
        assertThat(logLine.get("data").stringValue()).isEqualTo("<xml attr=\"val\">&amp;</xml>");
        assertThat(logLine.get("dataPresentation").stringValue()).isEqualTo("\u0414\u0430\u043d\u043d\u044b\u0435: \u043a\u0438\u0440\u0438\u043b\u043b\u0438\u0446\u0430");

        var metadata = stream.get("values").get(0).get(2);
        assertThat(metadata.get("user").stringValue()).isEqualTo("\u0410\u0434\u043c\u0438\u043d\u0438\u0441\u0442\u0440\u0430\u0442\u043e\u0440");

        assertThat(stream.get("stream").get("database").stringValue()).isEqualTo("\u0442\u0435\u0441\u0442\u043e\u0432\u0430\u044f-\u0431\u0434");
    }

    @Test
    void buildPushPayload_emptyDatabaseName_usesUnknown() throws Exception {
        var item = TestDataGenerator.builder().build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "");
        var root = MAPPER.readTree(payload);

        var database = root.get("streams").get(0).get("stream").get("database").stringValue();
        assertThat(database).isEqualTo("unknown");
    }

    @Test
    void buildPushPayload_emptyApplication_usesUnknown() throws Exception {
        var item = TestDataGenerator.builder()
                .application("")
                .severity(Severity.ERROR)
                .event("Event")
                .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                .build();

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "db");
        var root = MAPPER.readTree(payload);

        var application = root.get("streams").get(0).get("stream").get("application").stringValue();
        assertThat(application).isEqualTo("unknown");
    }

    @Test
    void compressGzip_emptyInput_producesValidGzip() throws Exception {
        byte[] compressed = LokiPayloadBuilder.compressGzip(new byte[0]);

        byte[] decompressed;
        try (var gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            decompressed = gis.readAllBytes();
        }

        assertThat(decompressed).isEmpty();
    }

    @Test
    void compressGzip_nullInput_throwsNpe() {
        assertThatNullPointerException()
                .isThrownBy(() -> LokiPayloadBuilder.compressGzip(null))
                .withMessageContaining("data must not be null");
    }

    @Test
    void compressGzip_roundTrip_dataPreserved() throws Exception {
        byte[] original = "{\"streams\":[{\"stream\":{\"job\":\"test\"},\"values\":[[\"1\",\"hello\"]]}]}".getBytes();

        byte[] compressed = LokiPayloadBuilder.compressGzip(original);

        byte[] decompressed;
        try (var gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            decompressed = gis.readAllBytes();
        }

        assertThat(decompressed).isEqualTo(original);
    }

    @Test
    void compressGzip_producesValidGzipMagicBytes() {
        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(TestDataGenerator.builder().build()), "db");

        byte[] compressed = LokiPayloadBuilder.compressGzip(payload);

        assertThat(compressed[0]).isEqualTo((byte) 0x1f);
        assertThat(compressed[1]).isEqualTo((byte) 0x8b);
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

        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item1, item2), "proddb");
        byte[] compressed = LokiPayloadBuilder.compressSnappy(payload);
        byte[] decompressed = Snappy.uncompress(compressed);

        var root = MAPPER.readTree(decompressed);
        assertThat(root.has("streams")).isTrue();
        assertThat(root.get("streams").size()).isGreaterThanOrEqualTo(1);

        boolean foundItem1 = false;
        boolean foundItem2 = false;
        for (JsonNode stream : root.get("streams")) {
            assertThat(stream.has("stream")).isTrue();
            assertThat(stream.has("values")).isTrue();
            var labels = stream.get("stream");
            assertThat(labels.get("job").stringValue()).isEqualTo("1c-eventlog");
            assertThat(labels.get("database").stringValue()).isEqualTo("proddb");

            for (JsonNode value : stream.get("values")) {
                assertThat(value).hasSize(3);
                var logLine = MAPPER.readTree(value.get(1).stringValue());
                long id = logLine.get("id").asLong();
                if (id == 1L) foundItem1 = true;
                if (id == 2L) foundItem2 = true;
            }
        }
        assertThat(foundItem1).isTrue();
        assertThat(foundItem2).isTrue();
    }
}
