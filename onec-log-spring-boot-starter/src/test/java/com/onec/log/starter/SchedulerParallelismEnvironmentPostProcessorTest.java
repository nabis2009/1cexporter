package com.onec.log.starter;

import org.apache.commons.logging.Log;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static com.onec.log.starter.SchedulerParallelismEnvironmentPostProcessor.PROPERTY_KEY;
import static com.onec.log.starter.SchedulerParallelismEnvironmentPostProcessor.SYSTEM_PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.core.env.StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME;

class SchedulerParallelismEnvironmentPostProcessorTest {

    /**
     * Values stay at or above the processor count on purpose: {@code jdk.virtualThreadScheduler.parallelism}
     * applies to the whole surefire fork, and while {@code @AfterEach} restores the property it cannot undo
     * an already-initialized scheduler. A low value here would park the entire module on a few carrier
     * threads.
     */
    private static final String SAFE_PARALLELISM = "64";

    // Recording log: the migration window replaces a startup failure with a warning, so "the warning was
    // actually emitted" is part of the contract, not just its wording. isWarnEnabled/isInfoEnabled are
    // stubbed true so that adding a conventional `if (log.isWarnEnabled())` guard later cannot turn these
    // assertions into silent no-ops — a mock answers false by default.
    private final Log recordedLog = mock(Log.class);

    {
        when(recordedLog.isWarnEnabled()).thenReturn(true);
        when(recordedLog.isInfoEnabled()).thenReturn(true);
    }

    private final DeferredLogFactory logFactory = supplier -> recordedLog;
    private final SchedulerParallelismEnvironmentPostProcessor processor =
            new SchedulerParallelismEnvironmentPostProcessor(logFactory);
    private final SpringApplication application = mock(SpringApplication.class);
    private String originalValue;
    private String originalPropertyKeyValue;

    @BeforeEach
    void saveOriginalSystemProperty() {
        originalValue = System.getProperty(SYSTEM_PROPERTY);
        System.clearProperty(SYSTEM_PROPERTY);
        // PROPERTY_KEY too: a leaked system property outranks the yaml source and would make
        // readsValueFromApplicationYaml fail depending on test order.
        originalPropertyKeyValue = System.getProperty(PROPERTY_KEY);
        System.clearProperty(PROPERTY_KEY);
    }

    @AfterEach
    void restoreOriginalSystemProperty() {
        restore(SYSTEM_PROPERTY, originalValue);
        restore(PROPERTY_KEY, originalPropertyKeyValue);
    }

    private static void restore(String key, String value) {
        if (value != null) {
            System.setProperty(key, value);
        } else {
            System.clearProperty(key);
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  ", "\t"})
    void doesNothingWhenPropertyNotSetOrBlank(String value) {
        var env = new MockEnvironment();
        if (value != null) {
            env.setProperty(PROPERTY_KEY, value);
        }

        processor.postProcessEnvironment(env, application);

        assertThat(System.getProperty(SYSTEM_PROPERTY)).isNull();
    }

    @Test
    void setsSystemPropertyWhenValid() {
        var env = new MockEnvironment();
        env.setProperty(PROPERTY_KEY, SAFE_PARALLELISM);

        processor.postProcessEnvironment(env, application);

        assertThat(System.getProperty(SYSTEM_PROPERTY)).isEqualTo(SAFE_PARALLELISM);
    }

    @Test
    void trimsPaddedValue() {
        var env = new MockEnvironment();
        env.setProperty(PROPERTY_KEY, "  " + SAFE_PARALLELISM + "  ");

        processor.postProcessEnvironment(env, application);

        assertThat(System.getProperty(SYSTEM_PROPERTY)).isEqualTo(SAFE_PARALLELISM);
    }

    // --- Value parsing (was exercised through postProcessEnvironment before 2.8; the strict branch now
    // depends on the property source, so the parser is tested directly) ---

    @ParameterizedTest
    @ValueSource(strings = {"abc", "3.5"})
    void throwsOnNonIntegerValue(String value) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SchedulerParallelismEnvironmentPostProcessor.parseParallelism(value))
                .withMessageContaining("must be a positive integer");
    }

    /**
     * 32768 is not an arbitrary large number: it is {@code ForkJoinPool.MAX_CAP + 1}. Without the upper
     * bound the value reaches {@code System.setProperty}, and the virtual thread subsystem then dies on
     * first use — {@code ExceptionInInitializerError}, then {@code NoClassDefFoundError} for every later
     * attempt, because {@code VirtualThread.<clinit>} is left in an erroneous state.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "-100", "32768", "2147483647"})
    void throwsOnValueOutsideSchedulerRange(String value) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SchedulerParallelismEnvironmentPostProcessor.parseParallelism(value))
                .withMessageContaining("must be between 1 and 32767");
    }

    @Test
    void acceptsTheSchedulerUpperBound() {
        assertThat(SchedulerParallelismEnvironmentPostProcessor.parseParallelism("32767")).isEqualTo(32767);
    }

    /** The message quotes the trimmed value: padding in a config file must not leak into the log. */
    @Test
    void parseErrorQuotesTrimmedValue() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SchedulerParallelismEnvironmentPostProcessor.parseParallelism("  abc  "))
                .withMessageEndingWith("got: abc");
    }

    // --- Ordering ---

    @Test
    void runsAfterConfigData() {
        assertThat(processor.getOrder())
                .isGreaterThan(org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor.ORDER);
    }

    /**
     * The defect this replaces: at {@code HIGHEST_PRECEDENCE} the post-processor ran before config data was
     * loaded, so a value in {@code application.yml} was silently ignored. Unit tests on {@link MockEnvironment}
     * cannot see that — only a real {@link SpringApplication} run can.
     */
    @Test
    void readsValueFromApplicationYaml() {
        SpringApplication app = new SpringApplication(EmptyConfiguration.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        app.setDefaultProperties(Map.of("spring.config.location", "classpath:scheduler-parallelism/"));

        try (ConfigurableApplicationContext context = app.run()) {
            assertThat(context.getEnvironment().getProperty(PROPERTY_KEY)).isEqualTo(SAFE_PARALLELISM);
            assertThat(System.getProperty(SYSTEM_PROPERTY)).isEqualTo(SAFE_PARALLELISM);
        }
    }

    // --- Property source classification ---

    @Test
    void valueFromSystemPropertiesIsNotConfigFile() {
        var env = environmentWithSource(SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, SAFE_PARALLELISM);

        String source = SchedulerParallelismEnvironmentPostProcessor.sourceName(env).orElseThrow();

        assertThat(source).isEqualTo(SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        assertThat(SchedulerParallelismEnvironmentPostProcessor.isPreexistingSource(source)).isTrue();
    }

    /**
     * Production shape: Boot attaches a "configurationProperties" wrapper at the head of the list which
     * answers for every key of every underlying source. Without skipping it the real origin is never
     * resolved — the strict -D/env branch becomes dead code and every value looks like a config file.
     * Reproduced against a real server before the guard was added.
     */
    @Test
    void attachedConfigurationPropertiesWrapperDoesNotShadowTheRealSource() {
        var env = environmentWithSource(SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, "abc");
        ConfigurationPropertySources.attach(env);

        String source = SchedulerParallelismEnvironmentPostProcessor.sourceName(env).orElseThrow();

        assertThat(source).isEqualTo(SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        assertThat(SchedulerParallelismEnvironmentPostProcessor.isPreexistingSource(source)).isTrue();
        assertThatIllegalArgumentException()
                .isThrownBy(() -> processor.postProcessEnvironment(env, application));
    }

    @Test
    void valueFromArbitrarySourceIsConfigFile() {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(
                new MapPropertySource("Config resource 'application.yml'", Map.of(PROPERTY_KEY, SAFE_PARALLELISM)));

        String source = SchedulerParallelismEnvironmentPostProcessor.sourceName(env).orElseThrow();

        assertThat(SchedulerParallelismEnvironmentPostProcessor.isPreexistingSource(source)).isFalse();
    }

    // --- Invalid value: strict for pre-existing sources, migration window for config files ---

    @ParameterizedTest
    @ValueSource(strings = {"abc", "0", "32768"})
    void invalidValueFromConfigFileDoesNotFailStartup(String value) {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(
                new MapPropertySource("Config resource 'application.yml'", Map.of(PROPERTY_KEY, value)));

        processor.postProcessEnvironment(env, application);

        assertThat(System.getProperty(SYSTEM_PROPERTY)).isNull();
        verify(recordedLog).warn(argThat(message -> String.valueOf(message).contains(value)));
    }

    /**
     * The warning replaces a startup failure, so it is the operator's only signal that the value was
     * dropped: it has to name both the value and the file it came from.
     */
    @Test
    void invalidValueAdvisoryNamesValueAndSource() {
        String message = SchedulerParallelismEnvironmentPostProcessor.invalidValueAdvisory(
                "  abc  ", "Config resource 'class path resource [application.yml]'");

        assertThat(message)
                .contains(PROPERTY_KEY)
                .contains("'abc'")
                .contains("application.yml")
                .contains("between 1 and 32767")
                .contains("configuration files");
    }

    @Test
    void invalidValueAdvisorySaysSoWhenSourceIsUnknown() {
        String message = SchedulerParallelismEnvironmentPostProcessor.invalidValueAdvisory(
                "abc", SchedulerParallelismEnvironmentPostProcessor.SOURCE_UNKNOWN);

        assertThat(message)
                .contains("could not be determined")
                .doesNotContain("source: unknown");
    }

    @Test
    void invalidValueFromSystemPropertiesStillThrows() {
        var env = environmentWithSource(SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, "abc");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> processor.postProcessEnvironment(env, application))
                .withMessageContaining("must be a positive integer");
    }

    // --- Migration advisory ---

    @Test
    void migrationAdvisoryOnlyForConfigFileSource() {
        assertThat(SchedulerParallelismEnvironmentPostProcessor.migrationAdvisory(true, 1, 8))
                .isPresent()
                .hasValueSatisfying(message -> assertThat(message).contains("configuration files"));
        assertThat(SchedulerParallelismEnvironmentPostProcessor.migrationAdvisory(false, 1, 8)).isEmpty();
        assertThat(SchedulerParallelismEnvironmentPostProcessor.migrationAdvisory(true, 64, 8)).isEmpty();
    }

    /** Replaces the JVM's real systemProperties source with an in-memory one — nothing leaks into the fork. */
    private static StandardEnvironment environmentWithSource(String sourceName, String value) {
        var env = new StandardEnvironment();
        env.getPropertySources().replace(sourceName, new MapPropertySource(sourceName, Map.of(PROPERTY_KEY, value)));
        return env;
    }

    @Configuration(proxyBeanMethods = false)
    static class EmptyConfiguration {
    }
}
