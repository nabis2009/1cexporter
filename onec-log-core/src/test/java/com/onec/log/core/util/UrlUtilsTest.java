package com.onec.log.core.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class UrlUtilsTest {

    @Test
    void stripsTheWholeTrailingSlashRun() {
        assertEquals("http://loki:3100", UrlUtils.stripTrailingSlashes("http://loki:3100/"));
        // A single-slash strip would leave this one broken, which is the whole point.
        assertEquals("http://loki:3100", UrlUtils.stripTrailingSlashes("http://loki:3100///"));
        assertEquals("http://loki:3100", UrlUtils.stripTrailingSlashes("http://loki:3100"));
    }

    @Test
    void keepsPathPrefixIntact() {
        // Legitimate behind a path-prefixing reverse proxy: validation checks scheme and host only.
        assertEquals("https://proxy/loki", UrlUtils.stripTrailingSlashes("https://proxy/loki/"));
        assertEquals("https://proxy/loki", UrlUtils.stripTrailingSlashes("https://proxy/loki"));
    }

    @Test
    void joinsWithoutDoublingTheSeparator() {
        assertEquals("http://loki:3100/loki/api/v1/push",
                UrlUtils.join("http://loki:3100/", "/loki/api/v1/push"));
        assertEquals("http://loki:3100/loki/api/v1/push",
                UrlUtils.join("http://loki:3100", "/loki/api/v1/push"));
        assertEquals("https://proxy/loki/loki/api/v1/push",
                UrlUtils.join("https://proxy/loki/", "/loki/api/v1/push"));
    }

    @Test
    void passesNullAndEmptyThrough() {
        assertNull(UrlUtils.stripTrailingSlashes(null));
        assertEquals("", UrlUtils.stripTrailingSlashes(""));
    }
}
