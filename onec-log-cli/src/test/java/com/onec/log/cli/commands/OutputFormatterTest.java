package com.onec.log.cli.commands;

import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("OutputFormatter")
class OutputFormatterTest {

    @Nested
    @DisplayName("escapeCsv")
    class EscapeCsv {

        @Test
        @DisplayName("should return empty string for null input")
        void shouldReturnEmptyForNull() {
            assertThat(OutputFormatter.escapeCsv(null)).isEmpty();
        }

        @Test
        @DisplayName("should return empty string for empty input")
        void shouldReturnEmptyForEmpty() {
            assertThat(OutputFormatter.escapeCsv("")).isEmpty();
        }

        @Test
        @DisplayName("should return value unchanged when no special characters")
        void shouldReturnUnchangedWhenNoSpecialChars() {
            assertThat(OutputFormatter.escapeCsv("simple value")).isEqualTo("simple value");
        }

        @Test
        @DisplayName("should quote value containing comma")
        void shouldQuoteValueWithComma() {
            assertThat(OutputFormatter.escapeCsv("hello,world")).isEqualTo("\"hello,world\"");
        }

        @Test
        @DisplayName("should quote value containing newline")
        void shouldQuoteValueWithNewline() {
            assertThat(OutputFormatter.escapeCsv("line1\nline2")).isEqualTo("\"line1\nline2\"");
        }

        @Test
        @DisplayName("should quote value containing carriage return")
        void shouldQuoteValueWithCarriageReturn() {
            assertThat(OutputFormatter.escapeCsv("line1\rline2")).isEqualTo("\"line1\rline2\"");
        }

        @Test
        @DisplayName("should escape and quote value containing double quotes (RFC 4180)")
        void shouldEscapeAndQuoteDoubleQuotes() {
            assertThat(OutputFormatter.escapeCsv("He said \"hello\"")).isEqualTo("\"He said \"\"hello\"\"\"");
        }

        @Test
        @DisplayName("should escape quotes AND quote when value has both quotes and comma")
        void shouldHandleQuotesAndComma() {
            assertThat(OutputFormatter.escapeCsv("\"val\",other")).isEqualTo("\"\"\"val\"\",other\"");
        }

        @Test
        @DisplayName("should handle value that is just a double quote")
        void shouldHandleSingleQuote() {
            assertThat(OutputFormatter.escapeCsv("\"")).isEqualTo("\"\"\"\"");
        }

        @Test
        @DisplayName("should not alter value without special characters")
        void shouldNotAlterNormalValue() {
            String value = "normal text 123";
            assertThat(OutputFormatter.escapeCsv(value)).isSameAs(value);
        }

        @Test
        @DisplayName("should handle unicode content without quoting")
        void shouldHandleUnicode() {
            assertThat(OutputFormatter.escapeCsv("Привет мир")).isEqualTo("Привет мир");
        }

        @Test
        @DisplayName("should quote unicode content with comma")
        void shouldQuoteUnicodeWithComma() {
            assertThat(OutputFormatter.escapeCsv("Привет,мир")).isEqualTo("\"Привет,мир\"");
        }
    }

    @Nested
    @DisplayName("toJson")
    class ToJson {

        @Test
        @DisplayName("should serialize EventLogItem to JSON")
        void shouldSerializeToJson() throws Exception {
            EventLogItem item = TestDataGenerator.builder()
                    .user("TestUser")
                    .event("TestEvent")
                    .build();

            String json = OutputFormatter.toJson(item);

            assertThat(json)
                    .contains("\"user\":\"TestUser\"")
                    .contains("\"event\":\"TestEvent\"");
        }
    }

    @Nested
    @DisplayName("toLog")
    class ToLog {

        @Test
        @DisplayName("should format with timestamp, severity in brackets, and event name")
        void shouldFormatWithTimestampSeverityAndEvent() {
            EventLogItem item = TestDataGenerator.builder()
                    .event("TestEvent")
                    .build();

            String log = OutputFormatter.toLog(item);

            assertThat(log)
                    .startsWith("2024-01-15T")
                    .contains("[Информация]")
                    .contains("TestEvent")
                    .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}.*\\[Информация] TestEvent.*");
        }

        @Test
        @DisplayName("should include key-value fields for user, computer, and app")
        void shouldIncludeKeyValueFields() {
            EventLogItem item = TestDataGenerator.builder()
                    .event("SomeEvent")
                    .user("Admin")
                    .computer("SRV01")
                    .application("BackgroundJob")
                    .build();

            String log = OutputFormatter.toLog(item);

            assertThat(log)
                    .contains("user=\"Admin\"")
                    .contains("computer=\"SRV01\"")
                    .contains("app=\"BackgroundJob\"");
        }

        @Test
        @DisplayName("should escape special characters in log format")
        void shouldEscapeSpecialChars() {
            EventLogItem item = TestDataGenerator.builder()
                    .event("Test")
                    .comment("line1\nline2\ttab")
                    .build();

            String log = OutputFormatter.toLog(item);

            assertThat(log).contains("comment=\"line1\\nline2\\ttab\"");
        }

        @Test
        @DisplayName("should omit empty fields and zero-value numeric fields")
        void shouldOmitEmptyAndZeroFields() {
            EventLogItem item = TestDataGenerator.builder()
                    .event("Minimal")
                    .user(null)
                    .computer(null)
                    .application(null)
                    .build();

            String log = OutputFormatter.toLog(item);

            assertThat(log)
                    .doesNotContain("user=")
                    .doesNotContain("computer=")
                    .doesNotContain("app=")
                    .doesNotContain("session=");
        }

        @Test
        @DisplayName("should include transaction status when present")
        void shouldIncludeTransactionStatus() {
            EventLogItem item = TestDataGenerator.builder()
                    .event("TxEvent")
                    .transactionNumber(42L)
                    .build();

            String log = OutputFormatter.toLog(item);

            assertThat(log)
                    .contains("txStatus=\"Зафиксирована\"")
                    .contains("txNumber=42");
        }
    }

    @Nested
    @DisplayName("toCsv")
    class ToCsv {

        @Test
        @DisplayName("should produce CSV header-compatible row")
        void shouldProduceCsvRow() {
            EventLogItem item = TestDataGenerator.builder()
                    .user("User1")
                    .event("Event1")
                    .build();

            String csv = OutputFormatter.toCsv(item);

            assertThat(csv).contains("User1").contains("Event1");
        }

        @Test
        @DisplayName("should escape comma in fields")
        void shouldEscapeCommaInFields() {
            EventLogItem item = TestDataGenerator.builder()
                    .comment("has,comma")
                    .build();

            String csv = OutputFormatter.toCsv(item);

            assertThat(csv).contains("\"has,comma\"");
        }
    }
}
