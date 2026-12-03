package com.onec.log.core.util;

/**
 * Helpers for composing backend URLs from an operator-supplied host and a fixed API path.
 *
 * <p>Every HTTP storage builds its endpoint as {@code host + FIXED_PATH}. Operators routinely write
 * the host with a trailing slash ({@code http://loki:3100/}), which turns the endpoint into
 * {@code http://loki:3100//loki/api/v1/push}. Most servers tolerate the double slash; a reverse
 * proxy matching on an exact path does not, and the resulting 404 is retried until the export for
 * that node dies.
 */
public final class UrlUtils {

    private UrlUtils() {
    }

    /**
     * Removes every trailing {@code /} from {@code url}, leaving the rest untouched.
     *
     * <p>The whole tail, not a single character: {@code http://loki:3100//} is just as broken as one
     * slash, and stripping one would leave it broken.
     *
     * <p>The path is deliberately preserved. A host of {@code https://proxy/loki} is a legitimate
     * configuration behind a path-prefixing reverse proxy — validation only checks scheme and host —
     * so trimming anything beyond the trailing slashes would break those deployments.
     *
     * @param url host URL, may be {@code null}
     * @return the URL without trailing slashes, or {@code null}/blank input unchanged
     */
    public static String stripTrailingSlashes(String url) {
        if (url == null || url.isEmpty()) {
            return url;
        }
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return end == url.length() ? url : url.substring(0, end);
    }

    /**
     * Joins a host URL and a fixed API path, tolerating a trailing slash on the host.
     *
     * @param host host URL as configured by the operator
     * @param path API path starting with {@code /}
     * @return the joined endpoint
     */
    public static String join(String host, String path) {
        return stripTrailingSlashes(host) + path;
    }
}
