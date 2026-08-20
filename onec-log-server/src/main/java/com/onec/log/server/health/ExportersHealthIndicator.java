package com.onec.log.server.health;

import com.onec.log.manager.ExportersManager;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.List;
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
            Health.Builder health = Health.up()
                .withDetail("activeExporters", manager.getActiveExportersCount());

            // Мёртвый watcher — деталь, а не DOWN. Этот эндпоинт опрашивает анонимный Docker
            // HEALTHCHECK, и опускать статус из-за транзиентного сбоя WatchService значило бы
            // перезапускать контейнер там, где экспортёры продолжают работать: перестаёт
            // подхватываться только добавление и удаление информационных баз.
            List<String> deadWatchers = manager.getDeadWatcherFolders();
            if (!deadWatchers.isEmpty()) {
                health.withDetail("watchersDead", deadWatchers);
            }
            return health.build();
        }
        return Health.down().build();
    }
}
