package com.onec.log.starter;

import java.io.Serial;

/**
 * Thrown when {@code onec.log.scheduler-parallelism} holds a value the virtual thread scheduler cannot use.
 *
 * <p>Extends {@link IllegalArgumentException} deliberately: that is what
 * {@link SchedulerParallelismEnvironmentPostProcessor} has always thrown, and keeping the supertype means
 * existing callers and tests that catch {@code IllegalArgumentException} keep working. The dedicated type
 * exists so {@link SchedulerParallelismFailureAnalyzer} can recognise the failure without matching on
 * message text.
 *
 * <p>It carries the raw value because the analyzer runs after the environment is gone (the failure happens
 * during {@code prepareEnvironment}, so there is no application context to ask) and the value would
 * otherwise have to be scraped back out of the message.
 *
 * @since 2.9.0
 */
public class SchedulerParallelismConfigurationException extends IllegalArgumentException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient String rawValue;

    public SchedulerParallelismConfigurationException(String rawValue, String message) {
        super(message);
        this.rawValue = rawValue;
    }

    /** The offending value, trimmed, exactly as it appeared in configuration. */
    public String getRawValue() {
        return rawValue;
    }

    /** Name of the configuration property that carried the value. */
    public String getPropertyName() {
        return SchedulerParallelismEnvironmentPostProcessor.PROPERTY_KEY;
    }
}
