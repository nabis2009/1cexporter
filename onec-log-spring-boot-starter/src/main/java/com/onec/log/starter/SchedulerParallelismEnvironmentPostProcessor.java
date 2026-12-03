package com.onec.log.starter;

import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.Optional;

/**
 * Sets the {@code jdk.virtualThreadScheduler.parallelism} system property
 * from {@code onec.log.scheduler-parallelism} before the application context
 * is created and before any virtual thread is spawned.
 *
 * <p>This post-processor runs just after {@link ConfigDataEnvironmentPostProcessor} so that the
 * property can be read from {@code application.yml} / {@code application.properties} as documented,
 * and still well before the context is created — the JVM reads the system property when the virtual
 * thread scheduler initializes, which happens later.
 *
 * <p><strong>Requires application restart</strong> to take effect — the JVM reads
 * this system property only once, during virtual thread subsystem initialization.
 *
 * <p><strong>An unusable value fails startup, whatever its source.</strong> 2.8 shipped a migration
 * window in which a bad value coming from a configuration file was downgraded to a warning, because
 * before 2.8 such a value was not read at all and a strict failure inside a patch release would have
 * repeated the very defect that change fixed. The window closed in 2.9 as announced; one property
 * now has one behaviour.
 *
 * @since 2.4.0
 * @see EnvironmentPostProcessor
 */
public class SchedulerParallelismEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String PROPERTY_KEY = "onec.log.scheduler-parallelism";
    static final String SYSTEM_PROPERTY = "jdk.virtualThreadScheduler.parallelism";

    /**
     * {@code ForkJoinPool.MAX_CAP} — the hard limit of the virtual thread scheduler. Anything above it makes
     * {@code VirtualThread.createDefaultScheduler} throw from {@code ForkJoinPool.<init>}, and because that
     * happens inside {@code VirtualThread.<clinit>} the class is left in an erroneous state: the first
     * virtual thread fails with {@code ExceptionInInitializerError} and every later one with
     * {@code NoClassDefFoundError}. Verified on openjdk 25.0.4 — 32767 starts, 32768 does not.
     *
     * <p>Rejecting it here turns an unrecoverable runtime failure into a startup failure with a readable
     * explanation, which is the whole point of validating this early.
     */
    static final int MAX_PARALLELISM = 32767;

    private final Log log;

    public SchedulerParallelismEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        // Deferred: this runs before the logging system is initialized, so a plain logger would bypass
        // logback entirely (levels, appenders, file output) and only reach the console. Deferred records
        // are replayed once logging starts.
        this.log = logFactory.getLog(SchedulerParallelismEnvironmentPostProcessor.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String value = environment.getProperty(PROPERTY_KEY);
        if (value == null || value.isBlank()) {
            return;
        }

        int parallelism = parseParallelism(value);

        System.setProperty(SYSTEM_PROPERTY, String.valueOf(parallelism));
        log.info("Virtual thread scheduler parallelism set to " + parallelism
                + " (" + SYSTEM_PROPERTY + ")");

        lowParallelismAdvisory(parallelism, Runtime.getRuntime().availableProcessors())
                .ifPresent(log::warn);
    }

    /**
     * Parses and range-checks the property value.
     *
     * <p>The exception is a {@link SchedulerParallelismConfigurationException} so that
     * {@link SchedulerParallelismFailureAnalyzer} can turn it into a readable startup message; it extends
     * {@link IllegalArgumentException}, which is what this method has always thrown.
     *
     * @throws SchedulerParallelismConfigurationException when the value is not an integer in
     *         {@code [1, MAX_PARALLELISM]}
     */
    static int parseParallelism(String value) {
        String trimmed = value.trim();
        int parallelism;
        try {
            parallelism = Integer.parseInt(trimmed);
        } catch (NumberFormatException _) {
            throw new SchedulerParallelismConfigurationException(trimmed,
                    PROPERTY_KEY + " must be a positive integer, got: " + trimmed);
        }

        if (parallelism < 1 || parallelism > MAX_PARALLELISM) {
            throw new SchedulerParallelismConfigurationException(trimmed,
                    PROPERTY_KEY + " must be between 1 and " + MAX_PARALLELISM + ", got: " + parallelism);
        }
        return parallelism;
    }

    /**
     * Warning for a value that caps parallelism below the processor count.
     *
     * <p>Not a defect in itself — the docs recommend it to limit CPU usage — but it is the one setting here
     * that silently changes throughput, and until 2.8 a value sitting in a configuration file was ignored
     * entirely. Anyone upgrading straight from 2.7 to 2.9 never saw the 2.8 migration warning, so the signal
     * stays; it is just no longer tied to where the value came from.
     */
    static Optional<String> lowParallelismAdvisory(int parallelism, int availableProcessors) {
        if (parallelism >= availableProcessors) {
            return Optional.empty();
        }
        return Optional.of(PROPERTY_KEY + "=" + parallelism + " is below the available processor count ("
                + availableProcessors + "): virtual threads will run on " + parallelism
                + " carrier thread(s). Intentional caps can ignore this message.");
    }

    @Override
    public int getOrder() {
        // After config data so that application.yml / application.properties are visible, and still long
        // before the context — and before the first virtual thread — is created.
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }
}
