package com.onec.log.exporter.util;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

public final class StorageUtils {

    private StorageUtils() {}

    /**
     * Parses an HTTP {@code Retry-After} header value (RFC 7231): either delta-seconds
     * (e.g. {@code "120"}) or an HTTP-date (e.g. {@code "Wed, 21 Oct 2015 07:28:00 GMT"}).
     * Used to honor a server-requested throttle as a lower bound on retry backoff (task 8.3.2).
     *
     * @param header the raw header value; may be null/blank
     * @return the requested delay (never negative), or empty if absent/unparseable
     */
    public static Optional<Duration> parseRetryAfter(String header) {
        if (header == null || header.isBlank()) {
            return Optional.empty();
        }
        String value = header.trim();
        try {
            long seconds = Long.parseLong(value);
            return seconds >= 0 ? Optional.of(Duration.ofSeconds(seconds)) : Optional.empty();
        } catch (NumberFormatException _) {
            // not delta-seconds; fall through to HTTP-date parsing
        }
        try {
            ZonedDateTime when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            Duration until = Duration.between(ZonedDateTime.now(when.getZone()), when);
            return Optional.of(until.isNegative() ? Duration.ZERO : until);
        } catch (RuntimeException _) {
            // not an HTTP-date either
            return Optional.empty();
        }
    }

    public static CompletableFuture<Void> delayedFuture(long millis, Executor executor) {
        return CompletableFuture.runAsync(() -> {},
                CompletableFuture.delayedExecutor(millis, TimeUnit.MILLISECONDS, executor));
    }

    /**
     * Exponential backoff with "equal jitter" — the capped exponential delay is randomized into
     * {@code [delay/2, delay]}. Jitter desynchronizes concurrent writer threads + spill replay so a
     * partial backend failure does not trigger a thundering herd (e.g. on OpenSearch). Shared by the
     * bulk retry layer and {@code ExponentialBackoffRetry} via {@link #applyJitter(long)} so the two
     * layers cannot drift apart again.
     */
    public static long calculateBackoffDelay(int attempt, long retryBaseDelayMs,
                                             Duration maxRetryTimeout, long defaultMaxRetryTimeoutSec) {
        long maxDelay = maxRetryTimeout != null
                ? maxRetryTimeout.toMillis()
                : defaultMaxRetryTimeoutSec * 1000L;
        long capped = (long) Math.min(maxDelay, retryBaseDelayMs * Math.pow(2, attempt));
        return applyJitter(capped);
    }

    /**
     * Applies equal jitter: returns a random value in {@code [delay/2, delay]}. Delays {@code <= 1} are
     * returned unchanged (no meaningful range to randomize).
     *
     * @param delay the computed (capped) backoff delay in milliseconds
     * @return the jittered delay in milliseconds
     */
    public static long applyJitter(long delay) {
        if (delay <= 1) {
            return delay;
        }
        long half = delay / 2;
        return ThreadLocalRandom.current().nextLong(half, delay + 1);
    }
}
