package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import com.onec.log.starter.properties.OnecLogLogstashProperties;

/**
 * Health indicator for Logstash cursor file storage.
 *
 * <p>Checks that the directory used by {@link com.onec.log.exporter.logstash.LogstashCursorStorage}
 * is accessible and writable. A temporary probe file is created and immediately deleted
 * to verify write access.
 *
 * <p>Only active when {@code onec.log.logstash.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.logstash", name = "enabled", havingValue = "true")
public class LogstashCursorHealthIndicator extends AbstractCursorHealthIndicator {

    public LogstashCursorHealthIndicator(OnecLogProperties properties) {
        super(resolveLogstashCursorDirectory(properties.getLogstash()), "Logstash");
    }

    static java.nio.file.Path resolveLogstashCursorDirectory(OnecLogLogstashProperties config) {
        if (config == null) {
            return resolveCursorDirectory(null);
        }
        return resolveCursorDirectory(config.getCursorFilePath());
    }
}
