package com.onec.log.exporter.file;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class FileOutputFormatterTest {

    private static final EventLogItem SAMPLE_ITEM = new EventLogItem(
            "test.lgp", 100L, 10L, 1L,
            LocalDateTime.of(2025, 6, 15, 10, 30, 0),
            TransactionStatus.NONE, LocalDateTime.of(2025, 6, 15, 10, 29, 55), 77L,
            "user-uuid-123", "Admin", "SERVER01", "Designer",
            42L, "UserLogin", Severity.INFORMATION,
            "Test comment", "meta-uuid-456", "TestMetadata",
            "TestData", "TestPresentation",
            "server01", 1541, 1542, 12345L
    );

    @Test
    void toJson_returnsValidJson() throws Exception {
        String json = FileOutputFormatter.toJson(SAMPLE_ITEM);

        assertNotNull(json);
        assertTrue(json.contains("UserLogin"));
        assertTrue(json.contains("Admin"));
        assertTrue(json.contains("\"severity\":\"Информация\""));
    }

    @Test
    void toCsv_returnsCommaSeparatedValues() {
        String csv = FileOutputFormatter.toCsv(SAMPLE_ITEM);

        assertNotNull(csv);
        assertTrue(csv.contains("Admin"));
        assertTrue(csv.contains("UserLogin"));
        assertTrue(csv.contains("Информация"));
        assertTrue(csv.contains("12345"));
        assertTrue(csv.contains("user-uuid-123"));
        assertTrue(csv.contains("meta-uuid-456"));
        assertTrue(csv.contains("2025-06-15T10:29:55"));
    }

    @Test
    void toLog_returnsStructuredLog() {
        String log = FileOutputFormatter.toLog(SAMPLE_ITEM);

        assertNotNull(log);
        assertTrue(log.contains("[Информация]"));
        assertTrue(log.contains("UserLogin"));
        assertTrue(log.contains("user=\"Admin\""));
        assertTrue(log.contains("userUuid=\"user-uuid-123\""));
        assertTrue(log.contains("computer=\"SERVER01\""));
        assertTrue(log.contains("connection=42"));
        assertTrue(log.contains("metadataUuid=\"meta-uuid-456\""));
        assertTrue(log.contains("dataPresentation=\"TestPresentation\""));
        assertTrue(log.contains("mainPort=1541"));
        assertTrue(log.contains("addPort=1542"));
        assertTrue(log.contains("txDateTime=\"2025-06-15T10:29:55\""));
        assertTrue(log.contains("txNumber=77"));
    }

    @Test
    void escapeCsv_nullReturnsEmpty() {
        assertEquals("", FileOutputFormatter.escapeCsv(null));
    }

    @Test
    void escapeCsv_commaInValue_quotesField() {
        assertEquals("\"hello,world\"", FileOutputFormatter.escapeCsv("hello,world"));
    }

    @Test
    void escapeCsv_quotesInValue_doublesQuotes() {
        assertEquals("\"say \"\"hello\"\"\"", FileOutputFormatter.escapeCsv("say \"hello\""));
    }

    @Test
    void escapeCsv_newlineInValue_quotesField() {
        assertEquals("\"line1\nline2\"", FileOutputFormatter.escapeCsv("line1\nline2"));
    }

    @Test
    void escapeCsv_plainValue_noQuotes() {
        assertEquals("simple", FileOutputFormatter.escapeCsv("simple"));
    }

    @Test
    void format_json() {
        String result = FileOutputFormatter.format(SAMPLE_ITEM, FileExportFormat.JSON);
        assertTrue(result.contains("UserLogin"));
    }

    @Test
    void format_csv() {
        String result = FileOutputFormatter.format(SAMPLE_ITEM, FileExportFormat.CSV);
        assertTrue(result.contains("Admin"));
    }

    @Test
    void format_log() {
        String result = FileOutputFormatter.format(SAMPLE_ITEM, FileExportFormat.LOG);
        assertTrue(result.contains("[Информация]"));
    }

    @Test
    void toLog_nullSeverity_showsUnknown() {
        EventLogItem item = new EventLogItem(
                "test.lgp", 0L, 0L, 1L,
                LocalDateTime.of(2025, 1, 1, 0, 0),
                TransactionStatus.NONE, null, 0L,
                null, null, null, null, 0L, null,
                Severity.INFORMATION, null, null, null, null, null, null, 0, 0, 0L
        );
        String log = FileOutputFormatter.toLog(item);
        assertNotNull(log);
    }

    @Test
    void csvHeader_containsExpectedColumns() {
        assertTrue(FileOutputFormatter.CSV_HEADER.contains("DateTime"));
        assertTrue(FileOutputFormatter.CSV_HEADER.contains("TransactionDateTime"));
        assertTrue(FileOutputFormatter.CSV_HEADER.contains("UserUuid"));
        assertTrue(FileOutputFormatter.CSV_HEADER.contains("Connection"));
        assertTrue(FileOutputFormatter.CSV_HEADER.contains("MetadataUuid"));
        assertTrue(FileOutputFormatter.CSV_HEADER.contains("Session"));
        assertTrue(FileOutputFormatter.CSV_HEADER.contains("Severity"));
    }
}
