package com.onec.log.server.health;

import com.onec.log.manager.ExportersManager;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;

@Component
public class ExportersHealthIndicator implements HealthIndicator {

    private final Optional<ExportersManager> exportersManager;

    public ExportersHealthIndicator(Optional<ExportersManager> exportersManager) {
        this.exportersManager = Objects.requireNonNull(exportersManager);
    }

    @Override
    public Health health() {
        if (exportersManager.isEmpty()) {
            return Health.up().build();
        }
        ExportersManager manager = exportersManager.get();
        if (manager.isRunning()) {
            return Health.up()
                .withDetail("activeExporters", manager.getActiveExportersCount())
                .build();
        }
        return Health.down().build();
    }
}
