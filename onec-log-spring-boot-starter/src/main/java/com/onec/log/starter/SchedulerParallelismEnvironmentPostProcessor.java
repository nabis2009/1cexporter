package com.onec.log.starter;

import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.CommandLinePropertySource;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;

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
     * <p>Rejecting it here turns an unrecoverable runtime failure into a startup message, and lets an
     * over-large value from a configuration file take the same migration path as any other bad value.
     */
    static final int MAX_PARALLELISM = 32767;

    /** Placeholder when no property source claims the key — classified as "new source", the safe default. */
    static final String SOURCE_UNKNOWN = "unknown";

    private final Log log;

    public SchedulerParallelismEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        // Deferred: this runs before the logging system is initialized, so a plain logger would bypass
        // logback entirely (levels, appenders, file output) and only reach the console. Deferred records
        // are replayed once logging starts, which matters for the migration warning below.
        this.log = logFactory.getLog(SchedulerParallelismEnvironmentPostProcessor.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String value = environment.getProperty(PROPERTY_KEY);
        if (value == null || value.isBlank()) {
            return;
        }

        String source = sourceName(environment).orElse(SOURCE_UNKNOWN);
        boolean fromConfigFile = !isPreexistingSource(source);

        int parallelism;
        try {
            parallelism = parseParallelism(value);
        } catch (IllegalArgumentException ex) {
            // Before 2.8 a value in a config file was never read, so a typo there was harmless. Turning it
            // into a startup failure inside a patch release would repeat the very defect this change fixes;
            // -D / env / CLI keep throwing, because for them nothing changed.
            // TODO(2.9): drop the migration window — unify on the strict failure.
            if (!fromConfigFile) {
                throw ex;
            }
            log.warn(invalidValueAdvisory(value, source));
            return;
        }

        System.setProperty(SYSTEM_PROPERTY, String.valueOf(parallelism));
        log.info("Virtual thread scheduler parallelism set to " + parallelism
                + " (" + SYSTEM_PROPERTY + ")");

        migrationAdvisory(fromConfigFile, parallelism, Runtime.getRuntime().availableProcessors())
                .ifPresent(log::warn);
    }

    /**
     * Parses and range-checks the property value.
     *
     * @throws IllegalArgumentException when the value is not an integer in {@code [1, MAX_PARALLELISM]}
     */
    static int parseParallelism(String value) {
        String trimmed = value.trim();
        int parallelism;
        try {
            parallelism = Integer.parseInt(trimmed);
        } catch (NumberFormatException _) {
            throw new IllegalArgumentException(PROPERTY_KEY + " must be a positive integer, got: " + trimmed);
        }

        if (parallelism < 1 || parallelism > MAX_PARALLELISM) {
            throw new IllegalArgumentException(PROPERTY_KEY + " must be between 1 and " + MAX_PARALLELISM
                    + ", got: " + parallelism);
        }
        return parallelism;
    }

    /**
     * Name of the property source that supplies {@link #PROPERTY_KEY}, in resolution order.
     *
     * <p>Kept separate from {@link #isPreexistingSource(String)} because the name also goes into the
     * warning text: for config data it carries the file path, without which an operator running several
     * profiles cannot tell which file to fix.
     *
     * <p><strong>The empty result is reachable and must stay handled.</strong> Skipping the attached
     * wrapper (below) also gives up the relaxed resolution it performs on behalf of sources that cannot do
     * it themselves — a key written as {@code onec.log.schedulerParallelism} in a file, for instance,
     * answers through the wrapper but not through {@code containsProperty} of the file source. Such a value
     * is still returned by {@code environment.getProperty}, so the caller sees a value with no source: it
     * falls back to {@link #SOURCE_UNKNOWN}, which classifies as "new source" — the safe side, since the
     * value is then reported rather than allowed to fail startup. The ordinary environment-variable case is
     * unaffected: {@code SystemEnvironmentPropertySource} does its own relaxed lookup.
     */
    static Optional<String> sourceName(ConfigurableEnvironment environment) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            // Skip the "configurationProperties" wrapper Boot attaches at the head of the list: it answers
            // for every key of every underlying source, so without this guard it always wins and the real
            // origin is never seen — the strict -D/env branch would be dead code and the warning would name
            // the wrapper instead of the file.
            if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)) {
                continue;
            }
            // containsProperty is enough for every standard source: SystemEnvironmentPropertySource
            // overrides it to resolve the relaxed ONEC_LOG_SCHEDULER_PARALLELISM form.
            if (source.containsProperty(PROPERTY_KEY)) {
                return Optional.of(source.getName());
            }
        }
        return Optional.empty();
    }

    /**
     * Whether the value comes from a source that was already effective before 2.8.
     *
     * <p>Only these three qualify. Everything else — config data files and {@code spring.application.json}
     * alike — used to be invisible here, because this post-processor ran at
     * {@link Ordered#HIGHEST_PRECEDENCE}, ahead of both. That is deliberate: the audience that needs the
     * migration warning is exactly the one whose value starts taking effect now.
     */
    static boolean isPreexistingSource(String sourceName) {
        return StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME.equals(sourceName)
                || StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME.equals(sourceName)
                || CommandLinePropertySource.COMMAND_LINE_PROPERTY_SOURCE_NAME.equals(sourceName);
    }

    /**
     * Warning that replaces the startup failure for an unusable value coming from a configuration file.
     *
     * <p>Extracted rather than inlined because this text <em>is</em> the safety net: it is the only signal
     * an operator gets that the value was dropped, so it must be covered by a test like every other
     * decision in this class.
     */
    static String invalidValueAdvisory(String value, String source) {
        String where = SOURCE_UNKNOWN.equals(source)
                ? "its property source could not be determined"
                : "source: " + source;
        return PROPERTY_KEY + " ignored: expected an integer between 1 and " + MAX_PARALLELISM
                + ", got '" + value.trim() + "' (" + where + "). Using the JVM default parallelism."
                + " Since 2.8 this property is also read from configuration files.";
    }

    /**
     * Warning for a value that silently starts taking effect on upgrade and lowers parallelism.
     *
     * <p>A value below the processor count is not a defect in itself — docs recommend it to cap CPU usage —
     * so the warning is scoped to values arriving from a source that used to be ignored.
     */
    static Optional<String> migrationAdvisory(boolean fromConfigFile, int parallelism, int availableProcessors) {
        if (!fromConfigFile || parallelism >= availableProcessors) {
            return Optional.empty();
        }
        return Optional.of(PROPERTY_KEY + "=" + parallelism + " is below the available processor count ("
                + availableProcessors + ") and now takes effect: since 2.8 the property is read from"
                + " configuration files as well, whereas earlier versions ignored it there."
                + " Virtual threads will run on " + parallelism + " carrier thread(s).");
    }

    @Override
    public int getOrder() {
        // After config data so that application.yml / application.properties are visible, and still long
        // before the context — and before the first virtual thread — is created.
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }
}
