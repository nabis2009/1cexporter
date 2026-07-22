package com.onec.log.server.config;

import com.onec.log.server.filter.RateLimitFilter;
import com.onec.log.server.util.ClientIpResolver;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Objects;
import java.util.function.Supplier;

@Configuration
@EnableConfigurationProperties(RateLimitProperties.class)
@ConditionalOnProperty(prefix = "onec.log.rate-limit", name = "enabled", havingValue = "true")
public class RateLimitConfig {

    private final RateLimitProperties properties;
    private final ClientIpResolver clientIpResolver;
    private final MeterRegistry meterRegistry;

    public RateLimitConfig(RateLimitProperties properties,
                           ClientIpResolver clientIpResolver,
                           MeterRegistry meterRegistry) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clientIpResolver = Objects.requireNonNull(clientIpResolver, "clientIpResolver must not be null");
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
    }

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration() {
        FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new RateLimitFilter(bucketSupplier(), clientIpResolver, properties, meterRegistry));
        registration.addUrlPatterns("/api/*");
        registration.setName("rateLimitFilter");
        registration.setOrder(1);
        return registration;
    }

    private Supplier<Bucket> bucketSupplier() {
        return () -> Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(properties.getCapacity())
                        .refillGreedy(properties.getRefillTokens(), properties.getRefillPeriod())
                        .build())
                .build();
    }
}
