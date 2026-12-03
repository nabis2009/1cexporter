package com.onec.log.starter;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/**
 * Turns a {@link SchedulerParallelismConfigurationException} into a readable startup message instead of a
 * bare stack trace.
 *
 * <p><strong>The no-argument constructor is load-bearing.</strong>
 * {@link SchedulerParallelismEnvironmentPostProcessor} fails inside {@code SpringApplication.prepareEnvironment},
 * i.e. before {@code createApplicationContext}, so {@code handleRunFailure} receives a {@code null} context and
 * {@code FailureAnalyzers} loads analyzers with no {@code ArgumentResolver}. Analyzers that declare a
 * constructor argument — Boot's own {@code InvalidConfigurationPropertyValueFailureAnalyzer} wants an
 * {@code Environment}, for one — are silently skipped at that point. Boot's
 * {@code ConfigDataNotFoundFailureAnalyzer} is the precedent: no-arg, and it serves the same phase.
 *
 * <p>For the same reason the analysis cannot name the file the value came from: there is no
 * {@code Environment} to ask for the origin.
 *
 * @since 2.9.0
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SchedulerParallelismFailureAnalyzer
        extends AbstractFailureAnalyzer<SchedulerParallelismConfigurationException> {

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, SchedulerParallelismConfigurationException cause) {
        String description = "The configuration property '" + cause.getPropertyName()
                + "' was set to '" + cause.getRawValue()
                + "', which the virtual thread scheduler cannot use. It must be an integer between 1 and "
                + SchedulerParallelismEnvironmentPostProcessor.MAX_PARALLELISM + ".";
        String action = "Correct the value wherever it is set — a configuration file, an environment"
                + " variable (ONEC_LOG_SCHEDULER_PARALLELISM), a -D system property or the command line —"
                + " or remove it entirely to fall back to the JVM default (the number of available"
                + " processors).";
        return new FailureAnalysis(description, action, cause);
    }
}
