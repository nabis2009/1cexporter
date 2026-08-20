package com.onec.log.server.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static com.onec.log.server.util.LogSanitizer.DEFAULT_MAX_LENGTH;
import static com.onec.log.server.util.LogSanitizer.sanitize;

class LogSanitizerTest {

    @Nested
    @DisplayName("control characters")
    class ControlCharacters {

        @ParameterizedTest
        @ValueSource(strings = {
                "\r",        // CR
                "\n",        // LF
                "\t",        // TAB
                "\u0000",    // NUL
                "\u000B",    // VT
                "\u000C",    // FF
                "\u001B",    // ESC — carries ANSI sequences into a terminal reading the log
                "\u007F",    // DEL
                "\u0085",    // NEL
                "\u2028",    // LINE SEPARATOR
                "\u2029"     // PARAGRAPH SEPARATOR
        })
        void replacesUnsafeCharacterWithUnderscore(String unsafe) {
            assertThat(sanitize("a" + unsafe + "b")).isEqualTo("a_b");
        }

        @Test
        void replacesPerCharacterNotPerRun() {
            // Пара CRLF обязана дать ровно два подчёркивания: схлопывающая регулярка
            // (`[\r\n\t]+`) дала бы одно и сломала ассерты AuditLoggerTest.
            assertThat(sanitize("a\r\nb")).isEqualTo("a__b");
        }

        @Test
        void keepsPrintableTextUnchanged() {
            assertThat(sanitize("action=DELETE_USER, target=admin"))
                    .isEqualTo("action=DELETE_USER, target=admin");
        }

        @Test
        void keepsNonLatinText() {
            assertThat(sanitize("пользователь")).isEqualTo("пользователь");
        }
    }

    @Nested
    @DisplayName("null and empty")
    class NullAndEmpty {

        @Test
        void nullBecomesLiteralNull() {
            assertThat(sanitize(null)).isEqualTo("null");
        }

        @Test
        void emptyStaysEmpty() {
            assertThat(sanitize("")).isEmpty();
        }
    }

    @Nested
    @DisplayName("truncation")
    class Truncation {

        @Test
        void valueAtLimitIsNotTruncated() {
            String value = "x".repeat(DEFAULT_MAX_LENGTH);

            assertThat(sanitize(value)).isEqualTo(value);
        }

        @Test
        void valueOverLimitIsTruncatedWithMarker() {
            String value = "x".repeat(DEFAULT_MAX_LENGTH + 1);

            String sanitized = sanitize(value);

            assertThat(sanitized).startsWith("x".repeat(DEFAULT_MAX_LENGTH));
            assertThat(sanitized).endsWith("...[truncated]");
        }

        @Test
        void customLimitIsHonoured() {
            assertThat(sanitize("abcdef", 3)).isEqualTo("abc...[truncated]");
        }

        @Test
        void truncationHappensAfterReplacement() {
            assertThat(sanitize("a\nc", 2)).isEqualTo("a_...[truncated]");
        }
    }

    @Nested
    @DisplayName("legacy audit rendering")
    class LegacyAuditRendering {

        /**
         * Эти две строки уже проверяет {@code AuditLoggerTest}; дублируются здесь дословно, чтобы
         * поломка контракта диагностировалась на утилите, а не на пяти её потребителях.
         */
        @Test
        void rendersLegacyAuditTargetAsBefore() {
            assertThat(sanitize("malicious\r\ninjection\ttab")).isEqualTo("malicious__injection_tab");
        }

        @Test
        void rendersLegacyAuditReasonAsBefore() {
            assertThat(sanitize("reason\nwith\rnewlines")).isEqualTo("reason_with_newlines");
        }
    }
}
