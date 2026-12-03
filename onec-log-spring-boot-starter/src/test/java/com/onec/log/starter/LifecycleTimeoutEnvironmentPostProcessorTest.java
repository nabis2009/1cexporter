package com.onec.log.starter;

import org.apache.commons.logging.Log;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static com.onec.log.starter.LifecycleTimeoutEnvironmentPostProcessor.ENABLED_KEY;
import static com.onec.log.starter.LifecycleTimeoutEnvironmentPostProcessor.FORCE_TIMEOUT_KEY;
import static com.onec.log.starter.LifecycleTimeoutEnvironmentPostProcessor.GRACEFUL_TIMEOUT_KEY;
import static com.onec.log.starter.LifecycleTimeoutEnvironmentPostProcessor.LIFECYCLE_TIMEOUT_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LifecycleTimeoutEnvironmentPostProcessorTest {

    private final Log recordedLog = mock(Log.class);

    {
        when(recordedLog.isInfoEnabled()).thenReturn(true);
    }

    private final DeferredLogFactory logFactory = supplier -> recordedLog;
    private final LifecycleTimeoutEnvironmentPostProcessor processor =
            new LifecycleTimeoutEnvironmentPostProcessor(logFactory);
    private final SpringApplication application = mock(SpringApplication.class);

    @Test
    void derivesTimeoutFromDefaultShutdownBudget() {
        MockEnvironment environment = new MockEnvironment();

        processor.postProcessEnvironment(environment, application);

        // 30 + 5 бюджета и 5 запаса. Дефолт Spring (30 с) короче бюджета — ради этого вывод и нужен.
        assertThat(environment.getProperty(LIFECYCLE_TIMEOUT_KEY)).isEqualTo("40s");
    }

    @Test
    void followsRaisedGracefulTimeout() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty(GRACEFUL_TIMEOUT_KEY, "120")
                .withProperty(FORCE_TIMEOUT_KEY, "10");

        processor.postProcessEnvironment(environment, application);

        // Ровно тот сценарий, ради которого значение не прибито гвоздём: поднятый graceful
        // (документированный при включённом spill) больше не упирается в чужой дедлайн.
        assertThat(environment.getProperty(LIFECYCLE_TIMEOUT_KEY)).isEqualTo("135s");
    }

    @Test
    void keepsExplicitTimeoutUntouched() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty(LIFECYCLE_TIMEOUT_KEY, "10s")
                .withProperty(GRACEFUL_TIMEOUT_KEY, "120");

        processor.postProcessEnvironment(environment, application);

        // Даже более короткое, чем бюджет: это выбор оператора, а не пропуск.
        assertThat(environment.getProperty(LIFECYCLE_TIMEOUT_KEY)).isEqualTo("10s");
    }

    @Test
    void staysOutOfTheWayWhenExportersAreDisabled() {
        MockEnvironment environment = new MockEnvironment().withProperty(ENABLED_KEY, "false");

        processor.postProcessEnvironment(environment, application);

        assertThat(environment.containsProperty(LIFECYCLE_TIMEOUT_KEY)).isFalse();
    }

    @Test
    void leavesTimeoutToSpringWhenBudgetIsUnparseable() {
        MockEnvironment environment = new MockEnvironment().withProperty(GRACEFUL_TIMEOUT_KEY, "тридцать");

        processor.postProcessEnvironment(environment, application);

        // Диагностику даст биндер @ConfigurationProperties; отказ старта здесь был бы дублем.
        assertThat(environment.containsProperty(LIFECYCLE_TIMEOUT_KEY)).isFalse();
    }

    @Test
    void keepsTimeoutPositiveOnNegativeBudget() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty(GRACEFUL_TIMEOUT_KEY, "-30")
                .withProperty(FORCE_TIMEOUT_KEY, "-5");

        processor.postProcessEnvironment(environment, application);

        assertThat(environment.getProperty(LIFECYCLE_TIMEOUT_KEY)).isEqualTo("5s");
    }

    @Test
    void runsAfterConfigDataSoConfigFilesAreVisible() {
        // Значения бюджета задаются в application.yml/properties; до загрузки config data их не видно.
        assertThat(processor.getOrder()).isGreaterThan(ConfigDataEnvironmentPostProcessor.ORDER);
    }

    /**
     * Тесты на {@link MockEnvironment} проверяют расчёт, но не то, что post-processor вообще
     * позовут: регистрация в {@code spring.factories} и порядок относительно загрузки конфигурации
     * видны только на настоящем запуске {@link SpringApplication}.
     */
    @Test
    void isAppliedOnRealApplicationBootstrap() {
        SpringApplication app = new SpringApplication(EmptyConfiguration.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(Banner.Mode.OFF);
        app.setDefaultProperties(Map.of("spring.config.location", "classpath:lifecycle-timeout/"));

        try (ConfigurableApplicationContext context = app.run()) {
            // 120 + 10 из конфигурационного файла плюс запас.
            assertThat(context.getEnvironment().getProperty(LIFECYCLE_TIMEOUT_KEY)).isEqualTo("135s");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class EmptyConfiguration {
    }
}
