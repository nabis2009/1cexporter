package com.onec.log.starter;

import org.apache.commons.logging.LogFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.diagnostics.FailureAnalyzer;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.support.SpringFactoriesLoader;

import java.util.List;

import static com.onec.log.starter.SchedulerParallelismEnvironmentPostProcessor.PROPERTY_KEY;
import static com.onec.log.starter.SchedulerParallelismEnvironmentPostProcessor.SYSTEM_PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

@ExtendWith(OutputCaptureExtension.class)
class SchedulerParallelismFailureAnalyzerTest {

    private final SchedulerParallelismFailureAnalyzer analyzer = new SchedulerParallelismFailureAnalyzer();

    private String originalSystemProperty;
    private String originalPropertyKeyValue;

    /**
     * Same discipline as {@link SchedulerParallelismEnvironmentPostProcessorTest}, and here it is what keeps
     * the end-to-end test honest: {@code SpringApplicationBuilder.properties} feeds defaultProperties, the
     * lowest-precedence source, so a system property leaked by another class would outrank the bad value and
     * the run would simply succeed — a green test asserting nothing.
     */
    @BeforeEach
    void clearSystemProperties() {
        originalSystemProperty = System.getProperty(SYSTEM_PROPERTY);
        originalPropertyKeyValue = System.getProperty(PROPERTY_KEY);
        System.clearProperty(SYSTEM_PROPERTY);
        System.clearProperty(PROPERTY_KEY);
    }

    @AfterEach
    void restoreSystemProperties() {
        restore(SYSTEM_PROPERTY, originalSystemProperty);
        restore(PROPERTY_KEY, originalPropertyKeyValue);
    }

    private static void restore(String key, String value) {
        if (value != null) {
            System.setProperty(key, value);
        } else {
            System.clearProperty(key);
        }
    }

    @Test
    void analyzesSchedulerParallelismException() {
        var cause = new SchedulerParallelismConfigurationException("abc", "bad value");

        FailureAnalysis analysis = analyzer.analyze(cause);

        assertThat(analysis).isNotNull();
        assertThat(analysis.getDescription())
                .contains(PROPERTY_KEY)
                .contains("'abc'")
                .contains("between 1 and 32767");
        assertThat(analysis.getAction()).isNotBlank().contains("ONEC_LOG_SCHEDULER_PARALLELISM");
        assertThat(analysis.getCause()).isSameAs(cause);
    }

    @Test
    void ignoresUnrelatedFailures() {
        assertThat(analyzer.analyze(new IllegalArgumentException("unrelated"))).isNull();
    }

    /**
     * The no-argument constructor is the load-bearing detail: the post-processor fails inside
     * {@code prepareEnvironment}, so {@code FailureAnalyzers} loads with no {@code ArgumentResolver} and any
     * analyzer declaring a constructor argument is skipped — Boot's own
     * {@code NoSuchBeanDefinitionFailureAnalyzer} and {@code InvalidConfigurationPropertyValueFailureAnalyzer}
     * among them. Loading with no resolver and the logging failure handler is exactly what
     * {@code FailureAnalyzers} does there; drop the handler and this call throws on the first such analyzer.
     */
    @Test
    void isRegisteredAndLoadableWithoutAnArgumentResolver() {
        List<FailureAnalyzer> analyzers = SpringFactoriesLoader.forDefaultResourceLocation().load(
                FailureAnalyzer.class,
                SpringFactoriesLoader.FailureHandler.logging(LogFactory.getLog(getClass())));

        assertThat(analyzers).hasAtLeastOneElementOfType(SchedulerParallelismFailureAnalyzer.class);
    }

    /**
     * The only test covering the whole chain: throw from an {@code EnvironmentPostProcessor} →
     * {@code handleRunFailure} with a null context → {@code FailureAnalyzers} → this analyzer → printed text.
     *
     * <p>If the text assertion ever flakes, move this test to its own class rather than weakening it: at
     * this phase {@code LoggingApplicationListener} has not run yet, so the block is printed through a
     * default-configured logback, and another test in the same fork that ran a full {@code SpringApplication}
     * may have left the logging system in a different state.
     */
    @Test
    void failedStartupPrintsAnalysisInsteadOfStackTrace(CapturedOutput output) {
        assertThatExceptionOfType(SchedulerParallelismConfigurationException.class)
                .isThrownBy(() -> new SpringApplicationBuilder(EmptyConfiguration.class)
                        .web(WebApplicationType.NONE)
                        .bannerMode(Banner.Mode.OFF)
                        .properties(PROPERTY_KEY + "=abc")
                        .run());

        assertThat(output).contains("Description:").contains(PROPERTY_KEY).contains("abc");
        assertThat(System.getProperty(SYSTEM_PROPERTY)).isNull();
    }

    @Configuration(proxyBeanMethods = false)
    static class EmptyConfiguration {
    }
}
