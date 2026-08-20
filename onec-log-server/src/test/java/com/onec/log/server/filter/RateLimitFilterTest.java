package com.onec.log.server.filter;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import org.slf4j.LoggerFactory;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.List;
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

    /**
     * Значение {@code clientIp} попадает в WARN-строку об исчерпании лимита; перенос строки внутри
     * него дал бы вторую строку в логе — готовую фальшивую запись.
     *
     * <p>Инъекция подаётся через {@code getRemoteAddr()}, а не через {@code X-Forwarded-For}:
     * после перехода на доверенные прокси резолвер отдаёт только проверенные IP-литералы, поэтому
     * заголовок этот путь больше не питает. Санитизация здесь — оставшийся эшелон защиты, и она
     * должна быть закреплена тестом, иначе будет снята как «недостижимая».
     */
    @Test
    void shouldSanitizeClientIpInRejectionLog() throws Exception {
        StringWriter responseWriter = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));
        when(request.getRemoteAddr())
                .thenReturn("1.2.3.4\r\nRate limit exceeded: clientIp=trusted, retryAfterSeconds=0");

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(RateLimitFilter.class);
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            filter.doFilter(request, response, filterChain);
            filter.doFilter(request, response, filterChain);

            assertThat(listAppender.list).hasSize(1);
            String message = listAppender.list.getFirst().getFormattedMessage();
            assertThat(message).doesNotContain("\r").doesNotContain("\n");
            assertThat(message).contains("clientIp=1.2.3.4__Rate limit exceeded");
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    /**
     * Находка W-22 в терминах rate limiting: пока брался левый элемент {@code X-Forwarded-For},
     * клиент менял его на каждый запрос и получал новый bucket, то есть лимит не срабатывал
     * никогда. Правый элемент дописывает прокси, поэтому ротация подделанных левых бессильна.
     */
    @Test
    void shouldNotLetForwardedForRotationDiluteTheBucket() throws Exception {
        StringWriter responseWriter = new StringWriter();
        lenient().when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));
        when(request.getRemoteAddr()).thenReturn("10.0.0.5");
        when(request.getHeader("X-Forwarded-For"))
                .thenReturn("1.1.1.1, 203.0.113.7")
                .thenReturn("2.2.2.2, 203.0.113.7")
                .thenReturn("3.3.3.3, 203.0.113.7");

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(2)
                        .refillGreedy(2, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier,
                new ClientIpResolver(true, List.of("10.0.0.0/8"), 10), properties, meterRegistry);

        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);

        verify(filterChain, times(2)).doFilter(request, response);
        verify(response).setStatus(429);
    }

    /**
     * Одному абоненту штатно выдаётся целый {@code /64}: без группировки он выдал бы 2^64 ключей,
     * а вытеснение выбросило бы bucket-ы легитимных клиентов.
     */
    @Test
    void shouldGroupIpv6ClientsByPrefix() throws Exception {
        StringWriter responseWriter = new StringWriter();
        lenient().when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));
        when(request.getRemoteAddr())
                .thenReturn("2001:db8::1")
                .thenReturn("2001:db8::dead:beef");

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);

        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);

        verify(filterChain, times(1)).doFilter(request, response);
        verify(response).setStatus(429);
    }

    @Test
    void shouldKeepDistinctIpv6PrefixesApart() throws Exception {
        when(request.getRemoteAddr())
                .thenReturn("2001:db8:0:1::1")
                .thenReturn("2001:db8:0:2::1");

        Supplier<Bucket> bucketSupplier = () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(1)
                        .refillGreedy(1, Duration.ofMinutes(1))
                        .build())
                .build();
        RateLimitFilter filter = new RateLimitFilter(bucketSupplier, UNTRUSTED_RESOLVER, properties, meterRegistry);

        filter.doFilter(request, response, filterChain);
        filter.doFilter(request, response, filterChain);

        verify(filterChain, times(2)).doFilter(request, response);
        verify(response, never()).setStatus(429);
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
