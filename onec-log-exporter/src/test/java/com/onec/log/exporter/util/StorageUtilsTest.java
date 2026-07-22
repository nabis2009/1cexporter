package com.onec.log.exporter.util;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import static org.assertj.core.api.Assertions.assertThat;

class StorageUtilsTest {

    @Test
    void calculateBackoffDelay_appliesEqualJitterWithinCappedExponential() {
        long base = 1000;
        long maxSec = 30;
        // attempt 2 → capped exponential = base * 2^2 = 4000ms (< 30s cap) → jitter into [2000, 4000].
        for (int i = 0; i < 200; i++) {
            long delay = StorageUtils.calculateBackoffDelay(2, base, Duration.ofSeconds(maxSec), maxSec);
            assertThat(delay).isBetween(2000L, 4000L);
        }
    }

    @Test
    void calculateBackoffDelay_respectsMaxCapBeforeJitter() {
        long base = 1000;
        // attempt 20 → 2^20 * 1000 hugely exceeds the 5s cap → capped to 5000 → jitter into [2500, 5000].
        for (int i = 0; i < 200; i++) {
            long delay = StorageUtils.calculateBackoffDelay(20, base, Duration.ofSeconds(5), 5);
            assertThat(delay).isBetween(2500L, 5000L);
        }
    }

    @Test
    void calculateBackoffDelay_isNotConstant_acrossCalls() {
        long base = 1000;
        boolean varied = false;
        long first = StorageUtils.calculateBackoffDelay(3, base, Duration.ofSeconds(30), 30);
        for (int i = 0; i < 100 && !varied; i++) {
            if (StorageUtils.calculateBackoffDelay(3, base, Duration.ofSeconds(30), 30) != first) {
                varied = true;
            }
        }
        assertThat(varied).as("jitter should produce varying delays").isTrue();
    }

    @Test
    void applyJitter_rangeAndSmallValues() {
        for (int i = 0; i < 200; i++) {
            assertThat(StorageUtils.applyJitter(1000)).isBetween(500L, 1000L);
        }
        assertThat(StorageUtils.applyJitter(1)).isEqualTo(1);
        assertThat(StorageUtils.applyJitter(0)).isZero();
    }

    // --- Retry-After parsing (task 8.3.2) ---------------------------------------------------------

    @Test
    void parseRetryAfter_deltaSeconds() {
        assertThat(StorageUtils.parseRetryAfter("120")).contains(Duration.ofSeconds(120));
        assertThat(StorageUtils.parseRetryAfter("  5 ")).contains(Duration.ofSeconds(5));
        assertThat(StorageUtils.parseRetryAfter("0")).contains(Duration.ZERO);
    }

    @Test
    void parseRetryAfter_httpDateInFutureYieldsPositiveDelay() {
        String httpDate = ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(60)
                .format(DateTimeFormatter.RFC_1123_DATE_TIME);
        assertThat(StorageUtils.parseRetryAfter(httpDate))
                .hasValueSatisfying(d -> assertThat(d.getSeconds()).isBetween(30L, 60L));
    }

    @Test
    void parseRetryAfter_httpDateInPastYieldsZero() {
        String pastDate = ZonedDateTime.now(java.time.ZoneOffset.UTC).minusHours(1)
                .format(DateTimeFormatter.RFC_1123_DATE_TIME);
        assertThat(StorageUtils.parseRetryAfter(pastDate)).contains(Duration.ZERO);
    }

    @Test
    void parseRetryAfter_invalidOrAbsentYieldsEmpty() {
        assertThat(StorageUtils.parseRetryAfter(null)).isEmpty();
        assertThat(StorageUtils.parseRetryAfter("")).isEmpty();
        assertThat(StorageUtils.parseRetryAfter("   ")).isEmpty();
        assertThat(StorageUtils.parseRetryAfter("soon")).isEmpty();
        assertThat(StorageUtils.parseRetryAfter("-5")).isEmpty();
    }
}
