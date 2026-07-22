package com.onec.log.exporter.loki;

import com.onec.log.exporter.loki.proto.Logproto;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.Test;
import org.xerial.snappy.Snappy;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.util.ObjectMapperFactory;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class LokiProtoPayloadBuilderTest {

    private static final JsonMapper MAPPER = ObjectMapperFactory.createDefault();

    @Test
    void buildProtobufPayload_nullItems_throwsNpe() {
        assertThatNullPointerException()
                .isThrownBy(() -> LokiProtoPayloadBuilder.buildProtobufPayload(null, "db"))
                .withMessageContaining("items must not be null");
    }

    @Test
    void buildProtobufPayload_emptyList_returnsEmptyPushRequest() throws Exception {
        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(), "testdb");

        var pushRequest = Logproto.PushRequest.parseFrom(payload);
        assertThat(pushRequest.getStreamsList()).isEmpty();
    }

    @Test
    void buildProtobufPayload_singleItem_correctLabelsAndLogLine() throws Exception {
        var item = createFullItem();

        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(item), "mydb");
        var pushRequest = Logproto.PushRequest.parseFrom(payload);

        assertThat(pushRequest.getStreamsList()).hasSize(1);

        var stream = pushRequest.getStreams(0);
        assertThat(stream.getLabels()).contains("job=\"1c-eventlog\"");
        assertThat(stream.getLabels()).contains("database=\"mydb\"");
        assertThat(stream.getLabels()).contains("severity=\"Ошибка\"");
        assertThat(stream.getLabels()).contains("application=\"1CV8\"");

        assertThat(stream.getEntriesList()).hasSize(1);

        var entry = stream.getEntries(0);
        assertThat(entry.getTimestamp().getSeconds()).isGreaterThan(0);

        var logLine = MAPPER.readTree(entry.getLine());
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
    void buildProtobufPayload_singleItem_correctStructuredMetadata() throws Exception {
        var item = createFullItem();

        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(item), "mydb");
        var pushRequest = Logproto.PushRequest.parseFrom(payload);

        var metadata = pushRequest.getStreams(0).getEntries(0).getStructuredMetadataList();

        assertThat(findMetadataValue(metadata, "event")).isEqualTo("Data.Write");
        assertThat(findMetadataValue(metadata, "user")).isEqualTo("Admin");
        assertThat(findMetadataValue(metadata, "userUuid")).isEqualTo("user-uuid-123");
        assertThat(findMetadataValue(metadata, "computer")).isEqualTo("SRV01");
        assertThat(findMetadataValue(metadata, "server")).isEqualTo("app-server");
        assertThat(findMetadataValue(metadata, "metadata")).isEqualTo("Catalog.Items");
        assertThat(findMetadataValue(metadata, "metadataUuid")).isEqualTo("meta-uuid-456");
        assertThat(findMetadataValue(metadata, "session")).isEqualTo("100");
        assertThat(findMetadataValue(metadata, "connection")).isEqualTo("200");
        assertThat(findMetadataValue(metadata, "transactionStatus")).isEqualTo("Зафиксирована");
    }

    @Test
    void buildProtobufPayload_multipleItems_groupedByLabels() throws Exception {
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

        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(item1, item2), "db");
        var pushRequest = Logproto.PushRequest.parseFrom(payload);

        assertThat(pushRequest.getStreamsList()).hasSize(2);
    }

    @Test
    void buildProtobufPayload_sameLabelSet_singleStream() throws Exception {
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

        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(item1, item2), "db");
        var pushRequest = Logproto.PushRequest.parseFrom(payload);

        assertThat(pushRequest.getStreamsList()).hasSize(1);
        assertThat(pushRequest.getStreams(0).getEntriesList()).hasSize(2);
    }

    @Test
    void buildProtobufPayload_sortsTimestampsWithinStream() throws Exception {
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

        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(later, earlier), "db");
        var pushRequest = Logproto.PushRequest.parseFrom(payload);

        var entries = pushRequest.getStreams(0).getEntriesList();
        assertThat(entries.get(0).getTimestamp().getSeconds())
                .isLessThan(entries.get(1).getTimestamp().getSeconds());
    }

    @Test
    void buildProtobufPayload_nullFields_omittedFromStructuredMetadata() throws Exception {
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

        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(item), "db");
        var pushRequest = Logproto.PushRequest.parseFrom(payload);

        var metadata = pushRequest.getStreams(0).getEntries(0).getStructuredMetadataList();
        assertThat(findMetadataValue(metadata, "event")).isNull();
        assertThat(findMetadataValue(metadata, "user")).isNull();
        assertThat(findMetadataValue(metadata, "userUuid")).isNull();
        assertThat(findMetadataValue(metadata, "computer")).isNull();
        assertThat(findMetadataValue(metadata, "server")).isNull();
        assertThat(findMetadataValue(metadata, "metadata")).isNull();
        assertThat(findMetadataValue(metadata, "metadataUuid")).isNull();
        assertThat(findMetadataValue(metadata, "session")).isNotNull();
        assertThat(findMetadataValue(metadata, "connection")).isNotNull();
        assertThat(findMetadataValue(metadata, "transactionStatus")).isNotNull();
    }

    @Test
    void buildProtobufPayload_nullDatabaseName_usesUnknown() throws Exception {
        var item = TestDataGenerator.builder().build();

        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(item), null);
        var pushRequest = Logproto.PushRequest.parseFrom(payload);

        assertThat(pushRequest.getStreams(0).getLabels()).contains("database=\"unknown\"");
    }

    @Test
    void buildProtobufPayload_timestampConversion_correctNanoseconds() throws Exception {
        var dateTime = LocalDateTime.of(2024, 1, 15, 10, 30, 0, 123_456_789);
        var item = TestDataGenerator.builder()
                .dateTime(dateTime)
                .build();

        byte[] payload = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(item), "db");
        var pushRequest = Logproto.PushRequest.parseFrom(payload);

        var timestamp = pushRequest.getStreams(0).getEntries(0).getTimestamp();
        long expectedSeconds = dateTime.toEpochSecond(java.time.ZoneOffset.UTC);
        assertThat(timestamp.getSeconds()).isEqualTo(expectedSeconds);
        assertThat(timestamp.getNanos()).isEqualTo(123_456_789);
    }

    @Test
    void buildCompressedProtobufPayload_snappyRoundTrip_dataPreserved() throws Exception {
        var item = createFullItem();

        byte[] compressed = LokiProtoPayloadBuilder.buildCompressedProtobufPayload(List.of(item), "mydb");
        byte[] decompressed = Snappy.uncompress(compressed);

        var pushRequest = Logproto.PushRequest.parseFrom(decompressed);
        assertThat(pushRequest.getStreamsList()).hasSize(1);
        assertThat(pushRequest.getStreams(0).getLabels()).contains("database=\"mydb\"");
    }

    @Test
    void buildCompressedProtobufPayload_emptyList_producesValidOutput() throws Exception {
        byte[] compressed = LokiProtoPayloadBuilder.buildCompressedProtobufPayload(List.of(), "db");
        byte[] decompressed = Snappy.uncompress(compressed);

        var pushRequest = Logproto.PushRequest.parseFrom(decompressed);
        assertThat(pushRequest.getStreamsList()).isEmpty();
    }

    @Test
    void buildCompressedProtobufPayload_nullItems_throwsNpe() {
        assertThatNullPointerException()
                .isThrownBy(() -> LokiProtoPayloadBuilder.buildCompressedProtobufPayload(null, "db"))
                .withMessageContaining("items must not be null");
    }

    @Test
    void formatLabels_correctFormat() {
        var item = TestDataGenerator.builder()
                .severity(Severity.ERROR)
                .application("1CV8")
                .build();

        String labels = LokiProtoPayloadBuilder.formatLabels("mydb", item, null);

        assertThat(labels).isEqualTo(
                "{job=\"1c-eventlog\", database=\"mydb\", severity=\"Ошибка\", application=\"1CV8\"}");
    }

    @Test
    void formatLabels_withStorageQualifier_addsInstanceLabel() {
        var item = TestDataGenerator.builder()
                .severity(Severity.ERROR)
                .application("1CV8")
                .build();

        String labels = LokiProtoPayloadBuilder.formatLabels("mydb", item, "ib0123456789abcd");

        assertThat(labels).isEqualTo(
                "{job=\"1c-eventlog\", database=\"mydb\", instance=\"ib0123456789abcd\", "
                        + "severity=\"Ошибка\", application=\"1CV8\"}");
    }

    @Test
    void buildLogLine_containsExpectedFields() throws Exception {
        var item = createFullItem();

        String logLine = LokiProtoPayloadBuilder.buildLogLine(item);

        var json = MAPPER.readTree(logLine);
        assertThat(json.get("id").asLong()).isEqualTo(42L);
        assertThat(json.get("comment").stringValue()).isEqualTo("test comment");
        assertThat(json.has("severity")).isFalse();
        assertThat(json.has("application")).isFalse();
        assertThat(json.has("event")).isFalse();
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

    private static String findMetadataValue(List<Logproto.LabelPairAdapter> metadata, String name) {
        return metadata.stream()
                .filter(lp -> lp.getName().equals(name))
                .map(Logproto.LabelPairAdapter::getValue)
                .findFirst()
                .orElse(null);
    }
}
