package com.onec.log.manager.watch;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;

/** Общее наблюдение для тестов других пакетов: его конструктор с подменой наблюдения — пакетный. */
public final class FolderWatchHubs {

    private static final AtomicInteger MARKERS = new AtomicInteger();

    private FolderWatchHubs() {
    }

    /** Общее наблюдение через подставное. */
    public static FolderWatchHub over(FakeWatch watch) {
        return new FolderWatchHub(() -> watch);
    }

    /** Общее наблюдение, мёртвое с рождения: {@code WatchService} не создался. */
    public static FolderWatchHub failingToOpen(IOException failure) {
        return new FolderWatchHub(() -> {
            throw failure;
        });
    }

    /**
     * Фабрика общих наблюдений через подставные: каждое созданное наблюдение — новое подставное, в списке
     * {@code watches} по порядку создания.
     */
    public static Supplier<FolderWatchHub> overNewFakes(List<FakeWatch> watches) {
        return () -> new FolderWatchHub(() -> {
            FakeWatch watch = new FakeWatch();
            watches.add(watch);
            return watch;
        });
    }

    /**
     * Дожидается, пока общее наблюдение выполнит всё, что поставлено в очередь регистраций: регистрации идут по одной,
     * и когда зарегистрирована новая папка-метка, все прежние шаги завершены — подписки присоединены к ключам.
     */
    public static void settle(FolderWatchHub hub, FakeWatch watch) {
        Path marker = Path.of("settle-marker-" + MARKERS.incrementAndGet()).toAbsolutePath();
        hub.subscribe(marker, Set.of(StandardWatchEventKinds.ENTRY_CREATE), new FolderWatchHub.Listener() {
            @Override
            public void onEvents(List<java.nio.file.WatchEvent<?>> events) {
                // метке события не нужны
            }

            @Override
            public void onLost(String reason) {
                // метке потеря не важна
            }

            @Override
            public void onBroken(Throwable cause) {
                // метке гибель не важна
            }
        });
        await().atMost(5, TimeUnit.SECONDS).until(() -> !watch.registrations(marker).isEmpty());
    }
}
