package com.onec.log.server.filter;

import com.onec.log.server.config.RateLimitProperties;
import com.onec.log.server.util.ClientIpResolver;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RateLimitFilterTest {

    private static final ClientIpResolver UNTRUSTED_RESOLVER = new ClientIpResolver(false);
    private static final ClientIpResolver TRUSTED_RESOLVER = new ClientIpResolver(true);

    @Mock
    private HttpServletRequest request;

    @Mock
    private HttpServletResponse response;

    @Mock
    private FilterChain filterChain;

    private RateLimitProperties properties;
    private MeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        properties = new RateLimitProperties();
        meterRegistry = new SimpleMeterRegistry();
    }

    @Test
    void shouldAllowRequestsWithinLimit() throws Exception {
        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(5)
                        .refillGreedy(5, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getRemoteAddr()).thenReturn("192.168.1.1");

        for (int i = 0; i < 5; i++) {
            filter.doFilter(request, response, filterChain);
        }

        verify(filterChain, times(5)).doFilter(request, response);
        verify(response, times(5)).setHeader(eq("X-Rate-Limit-Remaining"), anyString());
    }

    @Test
    void shouldBlockRequestsExceedingLimit() throws Exception {
        StringWriter responseWriter = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(2)
                        .refillGreedy(2, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getRemoteAddr()).thenReturn("192.168.1.2");

        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);

        verify(filterChain, times(2)).doFilter(request, response);
        verify(response).setStatus(429);
        verify(response).setHeader(eq("X-Rate-Limit-Retry-After-Seconds"), anyString());
        assertThat(responseWriter.toString()).contains("Too many requests");
    }

    @Test
    void shouldTrackDifferentClientsIndependently() throws Exception {
        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);

        when(request.getRemoteAddr()).thenReturn("192.168.1.3");
        filter.doFilter(request, response, filterChain);

        when(request.getRemoteAddr()).thenReturn("192.168.1.4");
        filter.doFilter(request, response, filterChain);

        verify(filterChain, times(2)).doFilter(request, response);
    }

    @Test
    void shouldExtractIpFromXForwardedForHeaderWhenTrusted() throws Exception {
        StringWriter responseWriter = new StringWriter();
        lenient().when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, TRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getHeader("X-Forwarded-For")).thenReturn("10.0.0.1, 192.168.1.1");

        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);

        verify(filterChain, times(1)).doFilter(request, response);
        verify(request, never()).getRemoteAddr();
    }

    @Test
    void shouldExtractIpFromXRealIpHeaderWhenTrusted() throws Exception {
        StringWriter responseWriter = new StringWriter();
        lenient().when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, TRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getHeader("X-Forwarded-For")).thenReturn(null);
        when(request.getHeader("X-Real-IP")).thenReturn("10.0.0.5");

        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);

        verify(filterChain, times(1)).doFilter(request, response);
        verify(request, never()).getRemoteAddr();
    }

    @Test
    void shouldIgnoreForwardedHeadersWhenNotTrusted() throws Exception {
        StringWriter responseWriter = new StringWriter();
        lenient().when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getRemoteAddr()).thenReturn("192.168.1.100");

        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);

        verify(filterChain, times(1)).doFilter(request, response);
        verify(request, never()).getHeader("X-Forwarded-For");
        verify(request, never()).getHeader("X-Real-IP");
    }

    @Test
    void shouldPreventIpSpoofingByDefault() throws Exception {
        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getRemoteAddr()).thenReturn("192.168.1.50");

        filter.doFilter(request, response, filterChain);

        verify(request, never()).getHeader("X-Forwarded-For");
        verify(request, never()).getHeader("X-Real-IP");
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void shouldReturnJsonErrorResponse() throws Exception {
        StringWriter responseWriter = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .initialTokens(0)
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getRemoteAddr()).thenReturn("192.168.1.6");

        filter.doFilter(request, response, filterChain);

        verify(response).setContentType("application/json");
        assertThat(responseWriter.toString())
                .contains("\"error\":\"Too many requests\"")
                .contains("\"retryAfterSeconds\":");
    }

    @Test
    void shouldThrowExceptionForNullBucketSupplier() {
        assertThatThrownBy(() -> new RateLimitFilter(null, UNTRUSTED_RESOLVER, properties, meterRegistry))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("bucketSupplier must not be null");
    }

    @Test
    void shouldThrowExceptionForNullClientIpResolver() {
        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        assertThatThrownBy(() -> new RateLimitFilter(bucketSupplier, null, properties, meterRegistry))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("clientIpResolver must not be null");
    }

    @Test
    void shouldThrowExceptionForNullProperties() {
        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        assertThatThrownBy(() -> new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, null, meterRegistry))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("properties must not be null");
    }

    @Test
    void shouldThrowExceptionForNullMeterRegistry() {
        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        assertThatThrownBy(() -> new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("meterRegistry must not be null");
    }

    @Test
    void shouldApplyFailOpenOnException() throws Exception {
        Supplier<Bucket> bucketSupplier = () -> {
            throw new RuntimeException("Bucket creation failed");
        };
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getRemoteAddr()).thenReturn("192.168.1.7");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
    }

    @Test
    void shouldUseCaffeineCache() throws Exception {
        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(10)
                        .refillGreedy(10, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);

        for (int i = 0; i < 100; i++) {
            when(request.getRemoteAddr()).thenReturn("10.0.0." + i);
            filter.doFilter(request, response, filterChain);
        }

        assertThat(filter.getBucketsSize()).isLessThanOrEqualTo(properties.getCacheMaxSize());
    }

    @Test
    void shouldRegisterCacheSizeGauge() throws Exception {
        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(10)
                        .refillGreedy(10, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getRemoteAddr()).thenReturn("10.0.0.1");

        filter.doFilter(request, response, filterChain);

        assertThat(meterRegistry.find("onec.log.ratelimit.cache.size").gauge()).isNotNull();
        assertThat(meterRegistry.find("onec.log.ratelimit.cache.size").gauge().value())
                .isGreaterThanOrEqualTo(0);
    }

    @Test
    void shouldIncrementRejectedCounter() throws Exception {
        StringWriter responseWriter = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);
        when(request.getRemoteAddr()).thenReturn("192.168.1.99");

        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);

        assertThat(meterRegistry.find("onec.log.ratelimit.rejected").counter()).isNotNull();
        assertThat(meterRegistry.find("onec.log.ratelimit.rejected").counter().count())
                .isEqualTo(2.0);
    }

    @Test
    void shouldUseConfigurableCacheMaxSize() {
        properties.setCacheMaxSize(500);
        properties.setCacheExpireAfterAccess(Duration.ofMinutes(5));

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(10)
                        .refillGreedy(10, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);

        assertThat(filter).isNotNull();
    }
}
