package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import com.onec.log.starter.properties.OnecLogLokiProperties;

/**
 * Health indicator for Loki cursor file storage.
 *
 * <p>Checks that the directory used for Loki cursor file storage
 * is accessible and writable. A temporary probe file is created and immediately deleted
 * to verify write access.
 *
 * <p>Only active when {@code onec.log.loki.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.loki", name = "enabled", havingValue = "true")
public class LokiCursorHealthIndicator extends AbstractCursorHealthIndicator {

    public LokiCursorHealthIndicator(OnecLogProperties properties) {
        super(resolveLokiCursorDirectory(properties.getLoki()), "Loki");
    }

    static java.nio.file.Path resolveLokiCursorDirectory(OnecLogLokiProperties config) {
        if (config == null) {
            return resolveCursorDirectory(null);
        }
        return resolveCursorDirectory(config.getCursorFilePath());
    }
}
