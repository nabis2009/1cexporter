package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import com.onec.log.starter.properties.OnecLogVictoriaLogsProperties;

/**
 * Health indicator for VictoriaLogs cursor file storage.
 *
 * <p>Checks that the directory used for VictoriaLogs cursor file storage
 * is accessible and writable.
 *
 * <p>Only active when {@code onec.log.victorialogs.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.victorialogs", name = "enabled", havingValue = "true")
public class VictoriaLogsCursorHealthIndicator extends AbstractCursorHealthIndicator {

    public VictoriaLogsCursorHealthIndicator(OnecLogProperties properties) {
        super(resolveVictoriaLogsCursorDirectory(properties.getVictorialogs()), "VictoriaLogs");
    }

    static java.nio.file.Path resolveVictoriaLogsCursorDirectory(OnecLogVictoriaLogsProperties config) {
        if (config == null) {
            return resolveCursorDirectory(null);
        }
        return resolveCursorDirectory(config.getCursorFilePath());
    }
}
