package com.onec.log.starter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

import static com.onec.log.starter.SchedulerParallelismEnvironmentPostProcessor.PROPERTY_KEY;
import static com.onec.log.starter.SchedulerParallelismEnvironmentPostProcessor.SYSTEM_PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;

class SchedulerParallelismEnvironmentPostProcessorTest {

    private final SchedulerParallelismEnvironmentPostProcessor processor = new SchedulerParallelismEnvironmentPostProcessor();
    private final SpringApplication application = mock(SpringApplication.class);
    private String originalValue;

    @BeforeEach
    void saveOriginalSystemProperty() {
        originalValue = System.getProperty(SYSTEM_PROPERTY);
        System.clearProperty(SYSTEM_PROPERTY);
    }

    @AfterEach
    void restoreOriginalSystemProperty() {
        if (originalValue != null) {
            System.setProperty(SYSTEM_PROPERTY, originalValue);
        } else {
            System.clearProperty(SYSTEM_PROPERTY);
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
        env.setProperty(PROPERTY_KEY, "4");

        processor.postProcessEnvironment(env, application);

        assertThat(System.getProperty(SYSTEM_PROPERTY)).isEqualTo("4");
    }

    @Test
    void trimsPaddedValue() {
        var env = new MockEnvironment();
        env.setProperty(PROPERTY_KEY, "  8  ");

        processor.postProcessEnvironment(env, application);

        assertThat(System.getProperty(SYSTEM_PROPERTY)).isEqualTo("8");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "3.5"})
    void throwsOnNonIntegerValue(String value) {
        var env = new MockEnvironment();
        env.setProperty(PROPERTY_KEY, value);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> processor.postProcessEnvironment(env, application))
                .withMessageContaining("must be a positive integer");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "-100"})
    void throwsOnNonPositiveValue(String value) {
        var env = new MockEnvironment();
        env.setProperty(PROPERTY_KEY, value);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> processor.postProcessEnvironment(env, application))
                .withMessageContaining("must be >= 1");
    }

    @Test
    void hasHighestPrecedenceOrder() {
        assertThat(processor.getOrder()).isEqualTo(Integer.MIN_VALUE);
    }
}
