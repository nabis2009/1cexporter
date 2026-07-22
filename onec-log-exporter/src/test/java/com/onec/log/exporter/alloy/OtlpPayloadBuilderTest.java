package com.onec.log.exporter.alloy;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.TestDataGenerator;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.logs.v1.SeverityNumber;
import io.opentelemetry.proto.resource.v1.Resource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class OtlpPayloadBuilderTest {

    @Nested
    @DisplayName("buildPayload")
    class BuildPayload {

        @Test
        @DisplayName("null items should throw NullPointerException")
        void buildPayload_nullItems_throwsNpe() {
            assertThatNullPointerException()
                    .isThrownBy(() -> OtlpPayloadBuilder.buildPayload(null, "db", Map.of()))
                    .withMessageContaining("items must not be null");
        }

        @Test
        @DisplayName("empty list should return valid empty protobuf")
        void buildPayload_emptyList_returnsValidEmptyProtobuf() throws Exception {
            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(), "testdb", Map.of());

            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);
            assertThat(request.getResourceLogsList()).isEmpty();
        }

        @Test
        @DisplayName("single item should create correct protobuf structure")
        void buildPayload_singleItem_correctStructure() throws Exception {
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

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item), "mydb", Map.of());
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);

            assertThat(request.getResourceLogsCount()).isEqualTo(1);
            ResourceLogs resourceLogs = request.getResourceLogs(0);

            assertThat(resourceLogs.getScopeLogsCount()).isEqualTo(1);
            ScopeLogs scopeLogs = resourceLogs.getScopeLogs(0);
            assertThat(scopeLogs.getScope().getName()).isEqualTo("com.onec.log.exporter");

            assertThat(scopeLogs.getLogRecordsCount()).isEqualTo(1);
            LogRecord logRecord = scopeLogs.getLogRecords(0);

            assertThat(logRecord.getSeverityNumber()).isEqualTo(SeverityNumber.SEVERITY_NUMBER_ERROR);
            assertThat(logRecord.getSeverityText()).isEqualTo("Ошибка");
            assertThat(logRecord.getBody().getStringValue()).isEqualTo("test comment");

            assertThat(findStringAttribute(logRecord, "onec.event")).hasValue("Data.Write");
            assertThat(findStringAttribute(logRecord, "onec.user")).hasValue("Admin");
            assertThat(findStringAttribute(logRecord, "onec.user.uuid")).hasValue("user-uuid-123");
            assertThat(findStringAttribute(logRecord, "onec.computer")).hasValue("SRV01");
            assertThat(findStringAttribute(logRecord, "onec.application")).hasValue("1CV8");
            assertThat(findStringAttribute(logRecord, "onec.server")).hasValue("app-server");
            assertThat(findStringAttribute(logRecord, "onec.metadata")).hasValue("Catalog.Items");
            assertThat(findStringAttribute(logRecord, "onec.metadata.uuid")).hasValue("meta-uuid-456");
            assertThat(findStringAttribute(logRecord, "onec.data")).hasValue("some data");
            assertThat(findStringAttribute(logRecord, "onec.data.presentation")).hasValue("data pres");
            assertThat(findIntAttribute(logRecord, "onec.connection")).hasValue(200L);
            assertThat(findIntAttribute(logRecord, "onec.session")).hasValue(100L);
            assertThat(findIntAttribute(logRecord, "onec.id")).hasValue(42L);
            assertThat(findIntAttribute(logRecord, "onec.main.port")).hasValue(1540L);
            assertThat(findIntAttribute(logRecord, "onec.add.port")).hasValue(1541L);
            assertThat(findStringAttribute(logRecord, "onec.transaction.status")).hasValue("Зафиксирована");
            assertThat(findStringAttribute(logRecord, "onec.transaction.datetime")).hasValue("2024-01-15T10:00");
            assertThat(findIntAttribute(logRecord, "onec.transaction.number")).hasValue(999L);
        }

        @Test
        @DisplayName("multiple items should create multiple log records")
        void buildPayload_multipleItems_multipleLogRecords() throws Exception {
            var item1 = TestDataGenerator.builder()
                    .id(1L)
                    .severity(Severity.INFORMATION)
                    .dateTime(LocalDateTime.of(2024, 1, 15, 10, 0, 0))
                    .build();
            var item2 = TestDataGenerator.builder()
                    .id(2L)
                    .severity(Severity.ERROR)
                    .dateTime(LocalDateTime.of(2024, 1, 15, 10, 1, 0))
                    .build();

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item1, item2), "db", Map.of());
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);

            ScopeLogs scopeLogs = request.getResourceLogs(0).getScopeLogs(0);
            assertThat(scopeLogs.getLogRecordsCount()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("Severity Mapping")
    class SeverityMapping {

        @Test
        @DisplayName("INFORMATION maps to SEVERITY_NUMBER_INFO (9)")
        void mapSeverity_information_returnsInfo() {
            assertThat(OtlpPayloadBuilder.mapSeverity(Severity.INFORMATION))
                    .isEqualTo(SeverityNumber.SEVERITY_NUMBER_INFO);
            assertThat(SeverityNumber.SEVERITY_NUMBER_INFO.getNumber()).isEqualTo(9);
        }

        @Test
        @DisplayName("WARNING maps to SEVERITY_NUMBER_WARN (13)")
        void mapSeverity_warning_returnsWarn() {
            assertThat(OtlpPayloadBuilder.mapSeverity(Severity.WARNING))
                    .isEqualTo(SeverityNumber.SEVERITY_NUMBER_WARN);
            assertThat(SeverityNumber.SEVERITY_NUMBER_WARN.getNumber()).isEqualTo(13);
        }

        @Test
        @DisplayName("ERROR maps to SEVERITY_NUMBER_ERROR (17)")
        void mapSeverity_error_returnsError() {
            assertThat(OtlpPayloadBuilder.mapSeverity(Severity.ERROR))
                    .isEqualTo(SeverityNumber.SEVERITY_NUMBER_ERROR);
            assertThat(SeverityNumber.SEVERITY_NUMBER_ERROR.getNumber()).isEqualTo(17);
        }

        @Test
        @DisplayName("NOTE maps to SEVERITY_NUMBER_DEBUG (5)")
        void mapSeverity_note_returnsDebug() {
            assertThat(OtlpPayloadBuilder.mapSeverity(Severity.NOTE))
                    .isEqualTo(SeverityNumber.SEVERITY_NUMBER_DEBUG);
            assertThat(SeverityNumber.SEVERITY_NUMBER_DEBUG.getNumber()).isEqualTo(5);
        }

        @Test
        @DisplayName("null maps to SEVERITY_NUMBER_UNSPECIFIED")
        void mapSeverity_null_returnsUnspecified() {
            assertThat(OtlpPayloadBuilder.mapSeverity(null))
                    .isEqualTo(SeverityNumber.SEVERITY_NUMBER_UNSPECIFIED);
        }
    }

    @Nested
    @DisplayName("Body Fallback")
    class BodyFallback {

        @Test
        @DisplayName("comment present should be used as body")
        void bodyFallback_commentPresent_usesComment() throws Exception {
            var item = TestDataGenerator.builder()
                    .comment("my comment")
                    .dataPresentation("my data pres")
                    .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                    .build();

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item), "db", Map.of());
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);
            LogRecord logRecord = request.getResourceLogs(0).getScopeLogs(0).getLogRecords(0);

            assertThat(logRecord.getBody().getStringValue()).isEqualTo("my comment");
        }

        @Test
        @DisplayName("no comment should fall back to dataPresentation")
        void bodyFallback_noComment_usesDataPresentation() throws Exception {
            var item = TestDataGenerator.builder()
                    .comment(null)
                    .dataPresentation("my data pres")
                    .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                    .build();

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item), "db", Map.of());
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);
            LogRecord logRecord = request.getResourceLogs(0).getScopeLogs(0).getLogRecords(0);

            assertThat(logRecord.getBody().getStringValue()).isEqualTo("my data pres");
        }

        @Test
        @DisplayName("empty comment should fall back to dataPresentation")
        void bodyFallback_emptyComment_usesDataPresentation() throws Exception {
            var item = new EventLogItem(
                    "test.lgp", 0L, 0L, 1L,
                    TestDataGenerator.DEFAULT_DATE_TIME,
                    TransactionStatus.NONE, null, 0L,
                    null, null, null, "App", 0L, "Event",
                    Severity.INFORMATION, "", null, null, null,
                    "fallback presentation", null, 0, 0, 0L
            );

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item), "db", Map.of());
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);
            LogRecord logRecord = request.getResourceLogs(0).getScopeLogs(0).getLogRecords(0);

            assertThat(logRecord.getBody().getStringValue()).isEqualTo("fallback presentation");
        }

        @Test
        @DisplayName("no comment and no dataPresentation should use empty string")
        void bodyFallback_noCommentNoDataPres_usesEmptyString() throws Exception {
            var item = new EventLogItem(
                    "test.lgp", 0L, 0L, 1L,
                    TestDataGenerator.DEFAULT_DATE_TIME,
                    TransactionStatus.NONE, null, 0L,
                    null, null, null, "App", 0L, "Event",
                    Severity.INFORMATION, null, null, null, null,
                    null, null, 0, 0, 0L
            );

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item), "db", Map.of());
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);
            LogRecord logRecord = request.getResourceLogs(0).getScopeLogs(0).getLogRecords(0);

            assertThat(logRecord.getBody().getStringValue()).isEmpty();
        }
    }

    @Nested
    @DisplayName("Timestamp Conversion")
    class TimestampConversion {

        @Test
        @DisplayName("should convert LocalDateTime to nanoseconds since epoch")
        void toNanos_correctConversion() {
            var dateTime = LocalDateTime.of(2024, 1, 15, 10, 30, 0, 123_456_789);

            long nanos = OtlpPayloadBuilder.toNanos(dateTime);

            long epochSecond = dateTime.toEpochSecond(ZoneOffset.UTC);
            long expected = epochSecond * 1_000_000_000L + dateTime.getNano();
            assertThat(nanos).isEqualTo(expected);
        }

        @Test
        @DisplayName("timestamp in LogRecord matches expected nanoseconds")
        void buildPayload_timestampInLogRecord_matchesNanos() throws Exception {
            var dateTime = LocalDateTime.of(2024, 6, 15, 12, 0, 0, 500_000_000);
            var item = TestDataGenerator.builder()
                    .dateTime(dateTime)
                    .build();

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item), "db", Map.of());
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);
            LogRecord logRecord = request.getResourceLogs(0).getScopeLogs(0).getLogRecords(0);

            long expectedNanos = dateTime.toEpochSecond(ZoneOffset.UTC) * 1_000_000_000L + dateTime.getNano();
            assertThat(logRecord.getTimeUnixNano()).isEqualTo(expectedNanos);
        }
    }

    @Nested
    @DisplayName("Resource Attributes")
    class ResourceAttributes {

        @Test
        @DisplayName("should include service.name attribute")
        void buildResource_containsServiceName() {
            Resource resource = OtlpPayloadBuilder.buildResource("db", Map.of());

            assertThat(findResourceAttribute(resource, "service.name"))
                    .hasValue("1c-eventlog");
        }

        @Test
        @DisplayName("should include service.namespace with database name")
        void buildResource_containsServiceNamespace() {
            Resource resource = OtlpPayloadBuilder.buildResource("mydb", Map.of());

            assertThat(findResourceAttribute(resource, "service.namespace"))
                    .hasValue("mydb");
        }

        @Test
        @DisplayName("should include db.system attribute")
        void buildResource_containsDbSystem() {
            Resource resource = OtlpPayloadBuilder.buildResource("db", Map.of());

            assertThat(findResourceAttribute(resource, "db.system"))
                    .hasValue("1c-enterprise");
        }

        @Test
        @DisplayName("should include db.name with database name")
        void buildResource_containsDbName() {
            Resource resource = OtlpPayloadBuilder.buildResource("proddb", Map.of());

            assertThat(findResourceAttribute(resource, "db.name"))
                    .hasValue("proddb");
        }

        @Test
        @DisplayName("null database name should use 'unknown'")
        void buildResource_nullDbName_usesUnknown() {
            Resource resource = OtlpPayloadBuilder.buildResource(null, Map.of());

            assertThat(findResourceAttribute(resource, "db.name"))
                    .hasValue("unknown");
            assertThat(findResourceAttribute(resource, "service.namespace"))
                    .hasValue("unknown");
        }

        @Test
        @DisplayName("empty database name should use 'unknown'")
        void buildResource_emptyDbName_usesUnknown() {
            Resource resource = OtlpPayloadBuilder.buildResource("", Map.of());

            assertThat(findResourceAttribute(resource, "db.name"))
                    .hasValue("unknown");
        }

        @Test
        @DisplayName("custom resource attributes should be added")
        void buildResource_customAttributes_added() {
            Map<String, String> custom = Map.of(
                    "deployment.environment", "production",
                    "host.name", "srv01"
            );

            Resource resource = OtlpPayloadBuilder.buildResource("db", custom);

            assertThat(findResourceAttribute(resource, "deployment.environment"))
                    .hasValue("production");
            assertThat(findResourceAttribute(resource, "host.name"))
                    .hasValue("srv01");
        }

        @Test
        @DisplayName("null custom attributes should not fail")
        void buildResource_nullCustomAttributes_doesNotFail() {
            Resource resource = OtlpPayloadBuilder.buildResource("db", null);

            assertThat(findResourceAttribute(resource, "service.name"))
                    .hasValue("1c-eventlog");
        }

        @Test
        @DisplayName("custom attributes visible in full payload")
        void buildPayload_customResourceAttributes_inPayload() throws Exception {
            var item = TestDataGenerator.builder().build();
            Map<String, String> custom = Map.of("custom.key", "custom-value");

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item), "db", custom);
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);
            Resource resource = request.getResourceLogs(0).getResource();

            assertThat(findResourceAttribute(resource, "custom.key"))
                    .hasValue("custom-value");
        }
    }

    @Nested
    @DisplayName("LogRecord Attributes")
    class LogRecordAttributes {

        @Test
        @DisplayName("all onec-prefixed attributes should be present for non-null fields")
        void buildLogRecord_allFieldsPresent_attributesWithOnecPrefix() {
            var item = TestDataGenerator.builder()
                    .id(10L)
                    .event("Data.Write")
                    .user("Admin")
                    .userUuid("uuid-1")
                    .computer("PC01")
                    .application("1CV8")
                    .connection(5L)
                    .metadata("Doc.Order")
                    .metadataUuid("meta-uuid")
                    .data("raw data")
                    .dataPresentation("pretty data")
                    .server("srv")
                    .mainPort(1540)
                    .addPort(1541)
                    .session(999L)
                    .transactionStatus(TransactionStatus.COMMITTED)
                    .transactionNumber(42L)
                    .transactionDateTime(LocalDateTime.of(2024, 3, 1, 12, 0))
                    .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                    .build();

            LogRecord logRecord = OtlpPayloadBuilder.buildLogRecord(item);

            assertThat(findStringAttribute(logRecord, "onec.event")).hasValue("Data.Write");
            assertThat(findStringAttribute(logRecord, "onec.user")).hasValue("Admin");
            assertThat(findStringAttribute(logRecord, "onec.user.uuid")).hasValue("uuid-1");
            assertThat(findStringAttribute(logRecord, "onec.computer")).hasValue("PC01");
            assertThat(findStringAttribute(logRecord, "onec.application")).hasValue("1CV8");
            assertThat(findIntAttribute(logRecord, "onec.connection")).hasValue(5L);
            assertThat(findStringAttribute(logRecord, "onec.metadata")).hasValue("Doc.Order");
            assertThat(findStringAttribute(logRecord, "onec.metadata.uuid")).hasValue("meta-uuid");
            assertThat(findStringAttribute(logRecord, "onec.data")).hasValue("raw data");
            assertThat(findStringAttribute(logRecord, "onec.data.presentation")).hasValue("pretty data");
            assertThat(findStringAttribute(logRecord, "onec.server")).hasValue("srv");
            assertThat(findIntAttribute(logRecord, "onec.main.port")).hasValue(1540L);
            assertThat(findIntAttribute(logRecord, "onec.add.port")).hasValue(1541L);
            assertThat(findIntAttribute(logRecord, "onec.session")).hasValue(999L);
            assertThat(findIntAttribute(logRecord, "onec.id")).hasValue(10L);
            assertThat(findStringAttribute(logRecord, "onec.transaction.status")).hasValue("Зафиксирована");
            assertThat(findStringAttribute(logRecord, "onec.transaction.datetime")).hasValue("2024-03-01T12:00");
            assertThat(findIntAttribute(logRecord, "onec.transaction.number")).hasValue(42L);
        }

        @Test
        @DisplayName("null string fields should not be added as attributes")
        void buildLogRecord_nullFields_notAddedAsAttributes() {
            var item = new EventLogItem(
                    "test.lgp", 0L, 0L, 1L,
                    TestDataGenerator.DEFAULT_DATE_TIME,
                    TransactionStatus.NONE, null, 0L,
                    null, null, null, null, 0L, null,
                    Severity.INFORMATION, null, null, null, null, null, null, 0, 0, 0L
            );

            LogRecord logRecord = OtlpPayloadBuilder.buildLogRecord(item);

            assertThat(findStringAttribute(logRecord, "onec.event")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.user")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.user.uuid")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.computer")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.application")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.metadata")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.metadata.uuid")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.data")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.data.presentation")).isEmpty();
            assertThat(findStringAttribute(logRecord, "onec.server")).isEmpty();
        }


        @Test
        @DisplayName("null transactionDateTime should not add attribute")
        void buildLogRecord_nullTransactionDateTime_notAdded() {
            var item = TestDataGenerator.builder()
                    .transactionDateTime(null)
                    .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                    .build();

            LogRecord logRecord = OtlpPayloadBuilder.buildLogRecord(item);

            assertThat(findStringAttribute(logRecord, "onec.transaction.datetime")).isEmpty();
        }
    }

    @Nested
    @DisplayName("GZIP Compression")
    class GzipCompression {

        @Test
        @DisplayName("compressGzip with null should throw NullPointerException")
        void compressGzip_null_throwsNpe() {
            assertThatNullPointerException()
                    .isThrownBy(() -> OtlpPayloadBuilder.compressGzip(null))
                    .withMessageContaining("data must not be null");
        }

        @Test
        @DisplayName("compressGzip should produce smaller output for large data")
        void compressGzip_largeData_producesSmaller() {
            var item = TestDataGenerator.builder()
                    .comment("A".repeat(1000))
                    .data("B".repeat(1000))
                    .build();
            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item), "db", Map.of());

            byte[] compressed = OtlpPayloadBuilder.compressGzip(payload);

            assertThat(compressed).hasSizeLessThan(payload.length);
        }

        @Test
        @DisplayName("compressGzip should produce valid GZIP magic bytes")
        void compressGzip_producesValidGzipMagicBytes() {
            byte[] payload = OtlpPayloadBuilder.buildPayload(
                    List.of(TestDataGenerator.builder().build()), "db", Map.of());

            byte[] compressed = OtlpPayloadBuilder.compressGzip(payload);

            assertThat(compressed[0]).isEqualTo((byte) 0x1f);
            assertThat(compressed[1]).isEqualTo((byte) 0x8b);
        }

        @Test
        @DisplayName("compressGzip roundtrip should preserve data")
        void compressGzip_roundTrip_dataPreserved() throws Exception {
            byte[] original = OtlpPayloadBuilder.buildPayload(
                    List.of(TestDataGenerator.builder().comment("test roundtrip").build()),
                    "db", Map.of());

            byte[] compressed = OtlpPayloadBuilder.compressGzip(original);

            byte[] decompressed;
            try (var gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                decompressed = gis.readAllBytes();
            }

            assertThat(decompressed).isEqualTo(original);

            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(decompressed);
            assertThat(request.getResourceLogsCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("compressGzip with empty input should produce valid GZIP")
        void compressGzip_emptyInput_producesValidGzip() throws Exception {
            byte[] compressed = OtlpPayloadBuilder.compressGzip(new byte[0]);

            byte[] decompressed;
            try (var gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                decompressed = gis.readAllBytes();
            }

            assertThat(decompressed).isEmpty();
        }
    }

    @Nested
    @DisplayName("Integration Tests")
    class IntegrationTests {

        @Test
        @DisplayName("buildPayload and compressGzip roundtrip should produce valid protobuf")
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

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item1, item2), "proddb",
                    Map.of("deployment.environment", "test"));
            byte[] compressed = OtlpPayloadBuilder.compressGzip(payload);

            byte[] decompressed;
            try (var gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                decompressed = gis.readAllBytes();
            }

            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(decompressed);
            assertThat(request.getResourceLogsCount()).isEqualTo(1);

            ResourceLogs resourceLogs = request.getResourceLogs(0);
            Resource resource = resourceLogs.getResource();
            assertThat(findResourceAttribute(resource, "service.name")).hasValue("1c-eventlog");
            assertThat(findResourceAttribute(resource, "db.name")).hasValue("proddb");
            assertThat(findResourceAttribute(resource, "deployment.environment")).hasValue("test");

            ScopeLogs scopeLogs = resourceLogs.getScopeLogs(0);
            assertThat(scopeLogs.getLogRecordsCount()).isEqualTo(2);

            LogRecord record1 = scopeLogs.getLogRecords(0);
            assertThat(record1.getSeverityNumber()).isEqualTo(SeverityNumber.SEVERITY_NUMBER_ERROR);
            assertThat(record1.getBody().getStringValue()).isEqualTo("Integration test");
            assertThat(findIntAttribute(record1, "onec.id")).hasValue(1L);

            LogRecord record2 = scopeLogs.getLogRecords(1);
            assertThat(record2.getSeverityNumber()).isEqualTo(SeverityNumber.SEVERITY_NUMBER_WARN);
            assertThat(findIntAttribute(record2, "onec.id")).hasValue(2L);
        }

        @Test
        @DisplayName("special characters in fields should be handled correctly")
        void buildPayload_specialCharacters_handledCorrectly() throws Exception {
            var item = TestDataGenerator.builder()
                    .comment("Line1\nLine2 with \"quotes\" and \\backslash")
                    .data("<xml attr=\"val\">&amp;</xml>")
                    .dataPresentation("\u0414\u0430\u043d\u043d\u044b\u0435: \u043a\u0438\u0440\u0438\u043b\u043b\u0438\u0446\u0430")
                    .user("\u0410\u0434\u043c\u0438\u043d\u0438\u0441\u0442\u0440\u0430\u0442\u043e\u0440")
                    .dateTime(TestDataGenerator.DEFAULT_DATE_TIME)
                    .build();

            byte[] payload = OtlpPayloadBuilder.buildPayload(List.of(item),
                    "\u0442\u0435\u0441\u0442\u043e\u0432\u0430\u044f-\u0431\u0434", Map.of());
            ExportLogsServiceRequest request = ExportLogsServiceRequest.parseFrom(payload);

            LogRecord logRecord = request.getResourceLogs(0).getScopeLogs(0).getLogRecords(0);
            assertThat(logRecord.getBody().getStringValue())
                    .isEqualTo("Line1\nLine2 with \"quotes\" and \\backslash");
            assertThat(findStringAttribute(logRecord, "onec.data"))
                    .hasValue("<xml attr=\"val\">&amp;</xml>");
            assertThat(findStringAttribute(logRecord, "onec.user"))
                    .hasValue("\u0410\u0434\u043c\u0438\u043d\u0438\u0441\u0442\u0440\u0430\u0442\u043e\u0440");

            Resource resource = request.getResourceLogs(0).getResource();
            assertThat(findResourceAttribute(resource, "db.name"))
                    .hasValue("\u0442\u0435\u0441\u0442\u043e\u0432\u0430\u044f-\u0431\u0434");
        }
    }

    // -- Helper methods --

    private static Optional<String> findStringAttribute(LogRecord logRecord, String key) {
        return logRecord.getAttributesList().stream()
                .filter(kv -> kv.getKey().equals(key))
                .map(kv -> kv.getValue().getStringValue())
                .findFirst();
    }

    private static Optional<Long> findIntAttribute(LogRecord logRecord, String key) {
        return logRecord.getAttributesList().stream()
                .filter(kv -> kv.getKey().equals(key))
                .map(kv -> kv.getValue().getIntValue())
                .findFirst();
    }

    private static Optional<String> findResourceAttribute(Resource resource, String key) {
        return resource.getAttributesList().stream()
                .filter(kv -> kv.getKey().equals(key))
                .map(kv -> kv.getValue().getStringValue())
                .findFirst();
    }
}
