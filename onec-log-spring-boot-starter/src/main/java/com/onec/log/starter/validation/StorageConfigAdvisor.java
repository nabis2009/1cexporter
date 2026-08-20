package com.onec.log.starter.validation;

import com.onec.log.starter.OnecLogProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Cross-field configuration advisor (tasks 5.2 / 8.5.2): emits non-fatal WARN advisories for storage
 * configurations that are valid but operationally risky. Unlike {@link ValidStorageConfigValidator}
 * (hard pass/fail per storage), these are advisory and never fail startup.
 *
 * <p>{@link #advisories(OnecLogProperties)} is pure (no logging, no Spring) so it is trivially testable;
 * {@link #logAdvisories(OnecLogProperties)} logs each message at WARN during auto-configuration.
 */
public final class StorageConfigAdvisor {

    private static final Logger log = LoggerFactory.getLogger(StorageConfigAdvisor.class);

    private StorageConfigAdvisor() {
    }

    /**
     * Returns cross-field advisory messages for the given configuration. Empty when nothing is risky.
     */
    public static List<String> advisories(OnecLogProperties props) {
        List<String> out = new ArrayList<>();
        if (props == null) {
            return out;
        }

        // deterministicIds=false on a bulk search backend → exactly-once dedup is not guaranteed; a
        // retried in-flight batch can produce duplicate documents. See docs/CONFIGURATION.md «Миграция на 2.5».
        if (props.getElasticsearch() != null && props.getElasticsearch().isEnabled()
                && !props.getElasticsearch().isDeterministicIds()) {
            out.add("Elasticsearch: deterministic-ids=false — exactly-once dedup not guaranteed; "
                    + "duplicates possible on retry. Set onec.log.elasticsearch.deterministic-ids=true if dedup is required.");
        }
        if (props.getOpensearch() != null && props.getOpensearch().isEnabled()
                && !props.getOpensearch().isDeterministicIds()) {
            out.add("OpenSearch: deterministic-ids=false — exactly-once dedup not guaranteed; "
                    + "duplicates possible on retry. Set onec.log.opensearch.deterministic-ids=true if dedup is required.");
        }

        // Logstash speaks plain TCP: LogstashNode.stripScheme drops whatever scheme is written in the url,
        // and TLS is switched on by sslVerificationEnabled/truststore instead. A scheme therefore promises
        // something the connection does not deliver — https:// in particular reads as "encrypted" while the
        // socket stays plain. The form is still accepted (it is what every pre-2.8 configuration looks like),
        // but it must not pass silently.
        if (props.getLogstash() != null && props.getLogstash().isEnabled()) {
            String logstashUrl = props.getLogstash().getUrl();
            if (logstashUrl != null && !logstashUrl.isBlank() && logstashUrl.contains("://")) {
                out.add("Logstash: onec.log.logstash.url=" + logstashUrl + " carries a URL scheme — a legacy "
                        + "form. The scheme is ignored (the connection is plain TCP either way) and TLS does "
                        + "NOT follow from https://; enable it with ssl-verification-enabled / truststore. "
                        + "Prefer the documented host:port form.");
            }
        }

        // Spill + file backend: spill buffers to local disk; for a file backend the data is already on the
        // same disk, so spill adds no durability (it is hard-disabled at runtime in SpillStorageFactoryDecorator).
        boolean spillEnabled = props.getSpill() != null && props.getSpill().isEnabled();
        boolean fileEnabled = props.getFile() != null && props.getFile().isEnabled();
        if (spillEnabled && fileEnabled) {
            out.add("Spill is enabled together with the File backend — spill provides no durability for a "
                    + "file sink (same local disk) and is hard-disabled at runtime for it.");
        }

        return out;
    }

    /** Logs each advisory at WARN. No-op when there is nothing to advise. */
    public static void logAdvisories(OnecLogProperties props) {
        for (String message : advisories(props)) {
            log.warn("Storage configuration advisory: {}", message);
        }
    }
}
