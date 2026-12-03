package com.onec.log.core.util;

import java.util.regex.Pattern;

/**
 * Redacts secrets from connection strings and URLs before they are logged.
 *
 * <p>Centralizes credential masking so every {@code logger.*(connectionString)} / {@code logger.*(url)}
 * call site can share one implementation instead of ad-hoc per-class patterns. Handles the secret-bearing
 * forms used across the storage backends:
 * <ul>
 *   <li>key=value connection-string params: {@code Password=}, {@code api_key=}, {@code apiKey=},
 *       {@code key_store_password=}, {@code trust_store_password=}, {@code bearer*=} (any case), and any
 *       key whose name ends in a {@code _}/{@code -}-separated {@code secret}/{@code token} segment
 *       ({@code client_secret=}, {@code access_token=}, {@code refresh_token=});</li>
 *   <li>URL user-info: {@code scheme://user:secret@host} → {@code scheme://user:***@host};</li>
 *   <li>HTTP {@code Authorization} headers: {@code Authorization: Bearer ...} / {@code Basic ...} /
 *       {@code ApiKey ...} / {@code Token ...};</li>
 *   <li>JSON string fields with secret names: {@code "password":"..."}, {@code "apiKey":"..."},
 *       {@code "bearerToken":"..."}, {@code "truststorePassword":"..."}, {@code "client_secret":"..."},
 *       {@code "accessToken":"..."}.</li>
 * </ul>
 *
 * <p>Conservative by design: when in doubt it leaves text untouched rather than corrupting diagnostics
 * (for example, free-form {@code Invalid password: must be ...} prose is left intact). Apply it to
 * the message/URL right before logging or returning to callers.
 */
public final class CredentialMasker {

    private static final String REDACTED = "***";

    /**
     * {@code key=value} secrets, terminated by {@code ; & whitespace} or end of string.
     *
     * <p>The leading {@code (?<![a-z0-9])} replaces a {@code \b} word boundary on purpose: {@code \b}
     * treats {@code _} as a word character, so it never fires between {@code _} and a key name and
     * {@code client_secret=}/{@code access_token=}/{@code refresh_token=} slipped through unmasked. The
     * negative lookbehind instead rejects only a preceding letter/digit, so it matches the trailing
     * {@code secret}/{@code token}/{@code password} segment after a {@code _} separator while still
     * leaving mid-word matches ({@code notasecret=}) untouched — keeping the class conservative.
     *
     * <p>This same separator-aware lookbehind makes {@code key_store_password=}, {@code trust_store_password=}
     * and the like redundant: their trailing {@code password} segment is already matched by the bare
     * {@code password} alternative (e.g. {@code trust_store_password=x} masks via {@code password=}). The
     * class is case-insensitive, so the lookbehind uses {@code [a-z0-9]} rather than a duplicated {@code [A-Za-z0-9]}.
     */
    private static final Pattern KEY_VALUE_SECRET = Pattern.compile(
            "(?i)(?<![a-z0-9])(password|api[_-]?key|secret|token|bearer(?:[_-]?token)?)\\s*=\\s*[^;&\\s]*");

    /**
     * URL user-info password: {@code scheme://user:secret@}.
     *
     * <p>The username segment is {@code *}, not {@code +}, on purpose: {@code scheme://:secret@host}
     * is a valid RFC 3986 form and the one Redis/RabbitMQ URLs actually use. With {@code +} that
     * password was left unmasked in logs. Widening it is safe — the pattern still requires the
     * {@code @}, so a plain {@code host:port} URL (e.g. {@code http://loki:3100/...}) never matches.
     */
    private static final Pattern URL_USERINFO = Pattern.compile(
            "(?i)([a-z][a-z0-9+.-]*://[^:/?#\\s]*:)[^@/?#\\s]+(@)");

    /**
     * HTTP {@code Authorization} header with an explicit auth scheme ({@code Bearer}, {@code Basic},
     * {@code ApiKey}, {@code Api-Key}, {@code Token}). Requiring the scheme keeps ordinary prose like
     * {@code authentication/authorization} untouched.
     */
    private static final Pattern AUTHORIZATION_HEADER = Pattern.compile(
            "(?i)(?<![a-z0-9])(authorization\\s*:\\s*(?:bearer|basic|api[_-]?key|token)\\s+)[^\\s,;\"']+");

    /**
     * JSON string fields whose name carries a secret ({@code "password":"..."},
     * {@code "truststorePassword":"..."}, {@code "client_secret":"..."}, {@code "accessToken":"..."}).
     * Supports escaped quotes inside values without backtracking; leaves mid-word names like
     * {@code "notasecret"} untouched.
     */
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(\"[A-Za-z0-9_-]*?(?:(?i:password|api[_-]?key|bearer(?:[_-]?token)?)|(?<![A-Za-z0-9])(?i:secret|token)|(?<=[a-z])(?:Secret|Token))\"\\s*:\\s*\")(?:[^\"\\\\]|\\\\.)*(\")");

    private CredentialMasker() {
    }

    /**
     * Returns {@code value} with known secrets redacted. {@code null} is returned as-is.
     *
     * @param value connection string, URL or arbitrary message that may embed credentials
     * @return the masked text, or {@code null} if the input was {@code null}
     */
    public static String mask(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String masked = KEY_VALUE_SECRET.matcher(value).replaceAll(m -> m.group(1) + "=" + REDACTED);
        masked = URL_USERINFO.matcher(masked).replaceAll("$1" + REDACTED + "$2");
        masked = AUTHORIZATION_HEADER.matcher(masked).replaceAll("$1" + REDACTED);
        masked = JSON_SECRET.matcher(masked).replaceAll("$1" + REDACTED + "$2");
        return masked;
    }
}
