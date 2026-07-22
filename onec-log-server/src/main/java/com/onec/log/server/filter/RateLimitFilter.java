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
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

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
            Bucket bucket = buckets.get(clientIp, _ -> bucketSupplier.get());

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
                log.warn("Rate limit exceeded: clientIp={}, retryAfterSeconds={}", clientIp, retryAfterSeconds);
            }
        } catch (Exception e) {
            log.error("Rate limit filter error, applying fail-open policy: error={}", e.getMessage(), e);
            filterChain.doFilter(servletRequest, servletResponse);
        }
    }

    long getBucketsSize() {
        return buckets.estimatedSize();
    }
}
