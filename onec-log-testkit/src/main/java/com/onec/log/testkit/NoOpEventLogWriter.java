package com.onec.log.testkit;

import com.onec.log.core.EventLogWriter;
import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Хранилище, которое принимает всё и не делает ничего.
 *
 * <p>Для тестов, которым нужен работающий бэкенд, но не нужен его результат: проверяется поведение
 * вокруг записи — что экспортёр вообще поднялся, что отказ снялся, что плановая остановка прошла, —
 * а не то, что именно доехало. Тест, которому важно содержимое пакетов, пишет свой накапливающий
 * writer.
 */
public final class NoOpEventLogWriter implements EventLogWriter {

    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(@NotNull List<EventLogItem> entities) {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void close() {
        // Закрывать нечего.
    }
}
