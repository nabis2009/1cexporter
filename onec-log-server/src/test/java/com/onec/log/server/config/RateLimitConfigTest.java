package com.onec.log.server.config;

import com.onec.log.server.filter.RateLimitFilter;
import com.onec.log.server.util.ClientIpResolver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of())
            .withConfiguration(UserConfigurations.of(MeterRegistryTestConfig.class, RateLimitConfig.class));

    @Test
    void shouldRegisterRateLimitFilterWhenEnabled() {
        contextRunner
                .withPropertyValues(
                        "onec.log.rate-limit.enabled=true",
                        "onec.log.rate-limit.capacity=50",
                        "onec.log.rate-limit.refill-tokens=50",
                        "onec.log.rate-limit.refill-period=60s"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(FilterRegistrationBean.class);
                    @SuppressWarnings("unchecked")
                    FilterRegistrationBean<RateLimitFilter> filterBean =
                            context.getBean("rateLimitFilterRegistration", FilterRegistrationBean.class);
                    assertThat(filterBean.getFilter()).isInstanceOf(RateLimitFilter.class);
                    assertThat(filterBean.getUrlPatterns()).contains("/api/*");
                    assertThat(filterBean.getOrder()).isEqualTo(1);
                });
    }

    @Test
    void shouldNotRegisterRateLimitFilterWhenDisabled() {
        contextRunner
                .withPropertyValues("onec.log.rate-limit.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(FilterRegistrationBean.class);
                });
    }

    @Test
    void shouldNotRegisterRateLimitFilterWhenPropertyMissing() {
        contextRunner
                .run(context -> {
                    assertThat(context).doesNotHaveBean(FilterRegistrationBean.class);
                });
    }

    @Test
    void shouldUseDefaultValuesWhenNotSpecified() {
        contextRunner
                .withPropertyValues("onec.log.rate-limit.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(FilterRegistrationBean.class);
                    RateLimitProperties properties = context.getBean(RateLimitProperties.class);
                    assertThat(properties.getCapacity()).isEqualTo(100);
                    assertThat(properties.getRefillTokens()).isEqualTo(100);
                    assertThat(properties.getRefillPeriod()).hasMinutes(1);
                    assertThat(properties.getCacheMaxSize()).isEqualTo(10_000);
                    assertThat(properties.getCacheExpireAfterAccess()).hasMinutes(10);
                });
    }

    @Configuration
    static class MeterRegistryTestConfig {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        ClientIpResolver clientIpResolver() {
            return new ClientIpResolver(false);
        }
    }
}
