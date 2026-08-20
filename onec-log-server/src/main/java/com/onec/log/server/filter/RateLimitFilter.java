package com.onec.log.server.filter;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.onec.log.server.config.RateLimitProperties;
import com.onec.log.server.util.ClientIpResolver;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static com.onec.log.server.util.LogSanitizer.URL_MAX_LENGTH;
import static com.onec.log.server.util.LogSanitizer.sanitize;

/**
 * Servlet filter implementing per-client IP rate limiting using token bucket algorithm.
 *
 * <p>Each unique client IP gets its own {@link Bucket} stored in a Caffeine cache
 * with configurable maximum size and expiration. The filter applies a fail-open policy
 * on internal errors to avoid blocking legitimate traffic.
 *
 * <p>Exposes Micrometer metrics for cache size and rejected request count to enable
 * monitoring and alerting on DDoS-like traffic patterns.
 */
public class RateLimitFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private static final String HEADER_RATE_LIMIT_REMAINING = "X-Rate-Limit-Remaining";
    private static final String HEADER_RATE_LIMIT_RETRY_AFTER = "X-Rate-Limit-Retry-After-Seconds";

    private final Cache<String, Bucket> buckets;
    private final Supplier<Bucket> bucketSupplier;
    private final ClientIpResolver clientIpResolver;
    private final Counter rejectedCounter;
    private final int ipv6PrefixLength;

    /**
     * Creates a new rate limit filter with metrics support.
     *
     * @param bucketSupplier factory for creating new token buckets per client IP
     * @param clientIpResolver resolver for extracting client IP from requests
     * @param properties rate limiting configuration properties
     * @param meterRegistry Micrometer registry for publishing metrics
     */
    public RateLimitFilter(Supplier<Bucket> bucketSupplier,
                           ClientIpResolver clientIpResolver,
                           RateLimitProperties properties,
                           MeterRegistry meterRegistry) {
        this.bucketSupplier = Objects.requireNonNull(bucketSupplier, "bucketSupplier must not be null");
        this.clientIpResolver = Objects.requireNonNull(clientIpResolver, "clientIpResolver must not be null");
        Objects.requireNonNull(properties, "properties must not be null");
        this.ipv6PrefixLength = properties.getIpv6PrefixLength();
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.buckets = Caffeine.newBuilder()
                .maximumSize(properties.getCacheMaxSize())
                .expireAfterAccess(properties.getCacheExpireAfterAccess())
                .build();

        meterRegistry.gauge("onec.log.ratelimit.cache.size", buckets, Cache::estimatedSize);

        this.rejectedCounter = Counter.builder("onec.log.ratelimit.rejected")
                .description("Total requests rejected by rate limiter")
                .register(meterRegistry);
    }

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain filterChain)
            throws IOException, ServletException {
        HttpServletRequest httpRequest = (HttpServletRequest) servletRequest;
        HttpServletResponse httpResponse = (HttpServletResponse) servletResponse;

        try {
            String clientIp = clientIpResolver.resolve(httpRequest);
            Bucket bucket = buckets.get(bucketKey(clientIp), _ -> bucketSupplier.get());

            ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);

            if (probe.isConsumed()) {
                httpResponse.setHeader(HEADER_RATE_LIMIT_REMAINING, String.valueOf(probe.getRemainingTokens()));
                filterChain.doFilter(servletRequest, servletResponse);
            } else {
                long retryAfterSeconds = TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill());
                httpResponse.setStatus(429);
                httpResponse.setHeader(HEADER_RATE_LIMIT_RETRY_AFTER, String.valueOf(retryAfterSeconds));
                httpResponse.setContentType("application/json");
                httpResponse.getWriter().write("{\"error\":\"Too many requests\",\"retryAfterSeconds\":" + retryAfterSeconds + "}");

                rejectedCounter.increment();
                log.warn("Rate limit exceeded: clientIp={}, retryAfterSeconds={}",
                        sanitize(clientIp), retryAfterSeconds);
            }
        } catch (Exception e) {
            log.error("Rate limit filter error, applying fail-open policy: error={}",
                    sanitize(e.getMessage(), URL_MAX_LENGTH), e);
            filterChain.doFilter(servletRequest, servletResponse);
        }
    }

    /**
     * Groups IPv6 clients by prefix; IPv4 addresses are used as-is.
     *
     * <p>A single subscriber is routinely handed a whole {@code /64}, so a per-address key would
     * let one client mint 2^64 buckets: its own limit would never trigger, and the eviction that
     * follows would drop the buckets of legitimate clients. The full address still goes to the
     * log line — the key is a grouping decision, not an anonymization one.
     *
     * <p>{@link InetAddress#ofLiteral} parses literals only and never resolves names, which is
     * what makes it safe to call on a value derived from a request header.
     */
    private String bucketKey(String clientIp) {
        if (clientIp == null || clientIp.indexOf(':') < 0) {
            return clientIp;
        }
        try {
            InetAddress address = InetAddress.ofLiteral(clientIp);
            if (!(address instanceof Inet6Address)) {
                return clientIp;
            }
            byte[] octets = address.getAddress();
            for (int bit = ipv6PrefixLength; bit < octets.length * Byte.SIZE; bit++) {
                octets[bit / Byte.SIZE] &= (byte) ~(1 << (7 - (bit % Byte.SIZE)));
            }
            return InetAddress.getByAddress(octets).getHostAddress() + "/" + ipv6PrefixLength;
        } catch (IllegalArgumentException | UnknownHostException _) {
            // Not a literal after all (e.g. "unknown"): key on the raw value rather than fail open.
            return clientIp;
        }
    }

    long getBucketsSize() {
        return buckets.estimatedSize();
    }
}
