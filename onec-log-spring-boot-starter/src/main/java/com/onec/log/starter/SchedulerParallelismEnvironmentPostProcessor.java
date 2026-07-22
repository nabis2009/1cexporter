package com.onec.log.starter;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Sets the {@code jdk.virtualThreadScheduler.parallelism} system property
 * from {@code onec.log.scheduler-parallelism} before the application context
 * is created and before any virtual thread is spawned.
 *
 * <p>This post-processor runs at {@link Ordered#HIGHEST_PRECEDENCE} to ensure
 * the system property is available when the virtual thread scheduler initializes.
 * If the property is not set, the JVM default (number of available processors) is used.
 *
 * <p><strong>Requires application restart</strong> to take effect — the JVM reads
 * this system property only once, during virtual thread subsystem initialization.
 *
 * @since 2.4.0
 * @see EnvironmentPostProcessor
 */
public class SchedulerParallelismEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String PROPERTY_KEY = "onec.log.scheduler-parallelism";
    static final String SYSTEM_PROPERTY = "jdk.virtualThreadScheduler.parallelism";

    private static final System.Logger log = System.getLogger(SchedulerParallelismEnvironmentPostProcessor.class.getName());

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String value = environment.getProperty(PROPERTY_KEY);
        if (value == null || value.isBlank()) {
            return;
        }

        int parallelism;
        try {
            parallelism = Integer.parseInt(value.trim());
        } catch (NumberFormatException _) {
            throw new IllegalArgumentException(PROPERTY_KEY + " must be a positive integer, got: " + value);
        }

        if (parallelism < 1) {
            throw new IllegalArgumentException(PROPERTY_KEY + " must be >= 1, got: " + parallelism);
        }

        System.setProperty(SYSTEM_PROPERTY, String.valueOf(parallelism));
        log.log(System.Logger.Level.INFO,
                "Virtual thread scheduler parallelism set to {0} (jdk.virtualThreadScheduler.parallelism)",
                parallelism);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
