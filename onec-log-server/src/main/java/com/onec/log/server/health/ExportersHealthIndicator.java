package com.onec.log.server.health;

import com.onec.log.manager.ExportersManager;
import com.onec.log.server.service.RegistrationLaunchFailureStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
public class ExportersHealthIndicator implements HealthIndicator {

    private final Optional<ExportersManager> exportersManager;
    private final Optional<RegistrationLaunchFailureStore> launchFailureStore;

    @Autowired
    public ExportersHealthIndicator(Optional<ExportersManager> exportersManager,
                                    Optional<RegistrationLaunchFailureStore> launchFailureStore) {
        this.exportersManager = Objects.requireNonNull(exportersManager);
        this.launchFailureStore = Objects.requireNonNull(launchFailureStore);
    }

    public ExportersHealthIndicator(Optional<ExportersManager> exportersManager) {
        this(exportersManager, Optional.empty());
    }

    @Override
    public Health health() {
        if (exportersManager.isEmpty()) {
            return Health.up().build();
        }
        ExportersManager manager = exportersManager.get();
        if (manager.isRunning()) {
            Health.Builder health = Health.up()
                .withDetail("activeExporters", manager.getActiveExportersCount())
                // Отказы — только числом и без смены статуса. Детали открываются анонимно одной
                // настройкой (show-details=always), а текст причины может нести строку подключения;
                // кто именно в отказе, показывает /api/status. UP — по той же причине, что у мёртвого
                // watcher'а ниже: сломанная конфигурация одного экспортёра не повод перезапускать
                // контейнер с остальными.
                .withDetail("failingExporters", manager.getFailingExportersCount());

            // Мёртвый watcher (перерегистрация исчерпана, поток вышел не по close() или общее
            // наблюдение за папками мертво — погибло или не создалось) — деталь, а не DOWN. Этот
            // эндпоинт опрашивает анонимный Docker HEALTHCHECK, и DOWN перезапускал бы контейнер
            // там, где экспортёры продолжают работать: перестаёт подхватываться только добавление и
            // удаление информационных баз. Отдаём только число, без путей ФС — по той же причине,
            // что у failingExporters выше (пути остаются в журнале сервера, #103).
            List<String> deadWatchers = manager.getDeadWatcherFolders();
            if (!deadWatchers.isEmpty()) {
                health.withDetail("watchersDead", deadWatchers.size());
            }
            // Отдельно от watchersDead (#162): наблюдатель жив, но последнее чтение 1CV8Clst.lst
            // упало и снимок не обновляется до починки файла. Только число, без путей ФС (#103).
            int watchersReadFailed = manager.getFailingReadWatchersCount();
            if (watchersReadFailed > 0) {
                health.withDetail("watchersReadFailed", watchersReadFailed);
            }
            int failedRegistrations = launchFailureStore.map(RegistrationLaunchFailureStore::count).orElse(0);
            if (failedRegistrations > 0) {
                health.withDetail("failedRegistrations", failedRegistrations);
            }
            return health.build();
        }
        return Health.down().build();
    }
}
