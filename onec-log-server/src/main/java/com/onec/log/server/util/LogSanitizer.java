package com.onec.log.server.util;

/**
 * Neutralizes request-supplied values before they reach a log line.
 *
 * <p>The console pattern emits the message as {@code %msg%n} without escaping, so a value
 * containing {@code \r\n} produces what looks like a second, independent log entry. For the audit
 * trail that is forgery: an attacker who controls a header can append a fabricated
 * {@code action=..., result=SUCCESS} record. Control characters are replaced rather than dropped
 * so the tampering stays visible in the output instead of silently disappearing.
 *
 * <p>Replacement is per character, not per run: a value with two consecutive control characters
 * yields two underscores. Callers' tests pin that shape.
 *
 * <p>This is not credential redaction — for that see {@code CredentialMasker} in
 * {@code onec-log-core}. The two are complementary and neither subsumes the other.
 */
public final class LogSanitizer {

    /** Default cap for short fields (IPs, user names, action names, targets). */
    public static final int DEFAULT_MAX_LENGTH = 256;

    /** Cap for URL-shaped fields ({@code Origin}, {@code Referer}) and exception messages. */
    public static final int URL_MAX_LENGTH = 512;

    private static final String TRUNCATION_SUFFIX = "...[truncated]";
    private static final String NULL_VALUE = "null";

    private LogSanitizer() {
        // utility class
    }

    /**
     * Sanitizes a value using {@link #DEFAULT_MAX_LENGTH}.
     *
     * @param value the value to sanitize, may be {@code null}
     * @return sanitized value, never {@code null}
     */
    public static String sanitize(String value) {
        return sanitize(value, DEFAULT_MAX_LENGTH);
    }

    /**
     * Sanitizes a value, replacing control characters and capping the length.
     *
     * @param value     the value to sanitize, may be {@code null}
     * @param maxLength maximum number of characters kept from {@code value}
     * @return sanitized value, never {@code null}; {@code "null"} for a {@code null} input,
     *         which preserves the audit trail's existing rendering of absent fields
     */
    public static String sanitize(String value, int maxLength) {
        if (value == null) {
            return NULL_VALUE;
        }

        int kept = Math.min(value.length(), maxLength);
        StringBuilder sanitized = new StringBuilder(kept);
        for (int i = 0; i < kept; i++) {
            char c = value.charAt(i);
            sanitized.append(isUnsafe(c) ? '_' : c);
        }
        if (value.length() > maxLength) {
            sanitized.append(TRUNCATION_SUFFIX);
        }
        return sanitized.toString();
    }

    /**
     * {@link Character#isISOControl} covers CR, LF, TAB, the whole C0 range, DEL and ESC — the
     * last one being what carries ANSI escape sequences into a terminal reading the log. NEL and
     * the Unicode line/paragraph separators are not ISO control characters but are treated as line
     * breaks by JSON log viewers and by some parsers, so they are neutralized too.
     */
    private static boolean isUnsafe(char c) {
        return Character.isISOControl(c)
                || c == '\u0085'    // NEL
                || c == '\u2028'    // LINE SEPARATOR
                || c == '\u2029';   // PARAGRAPH SEPARATOR
    }
}
