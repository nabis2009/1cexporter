package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import com.onec.log.starter.properties.OnecLogAlloyProperties;

/**
 * Health indicator for Alloy cursor file storage.
 *
 * <p>Checks that the directory used for Alloy cursor file storage
 * is accessible and writable. A temporary probe file is created and immediately deleted
 * to verify write access.
 *
 * <p>Only active when {@code onec.log.alloy.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.alloy", name = "enabled", havingValue = "true")
public class AlloyCursorHealthIndicator extends AbstractCursorHealthIndicator {

    public AlloyCursorHealthIndicator(OnecLogProperties properties) {
        super(resolveAlloyCursorDirectory(properties.getAlloy()), "Alloy");
    }

    static java.nio.file.Path resolveAlloyCursorDirectory(OnecLogAlloyProperties config) {
        if (config == null) {
            return resolveCursorDirectory(null);
        }
        return resolveCursorDirectory(config.getCursorFilePath());
    }
}
