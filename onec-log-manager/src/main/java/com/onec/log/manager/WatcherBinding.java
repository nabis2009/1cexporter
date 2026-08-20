package com.onec.log.manager;

import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Привязка {@link ClstWatcher} к идентификаторам хранилищ, в которые должны писать его инфобазы.
 *
 * <p>Маршрутизация живёт здесь, а не в отдельной карте {@code папка → storageIds} на уровне менеджера.
 * Карта, ключеванная папкой, не может выразить принадлежность идентификаторов конкретному watcher'у
 * (две регистрации одной папки под разными тегами сливаются в один набор) и переживает watcher,
 * который описывает. Держа привязку одним значением, мы делаем её время жизни равным времени жизни
 * элемента коллекции — отдельного шага очистки, который можно забыть, не остаётся.
 *
 * <p>{@code storageIds} копируется защитно и никогда не {@code null}: экземпляры сравниваются по
 * значению в {@code CopyOnWriteArrayList.remove} и в множестве исключённых watcher'ов, а изменяемый
 * список менял бы {@code hashCode} — и эти поиски начали бы молча промахиваться. Дубликаты
 * отбрасываются: повторный идентификатор дал бы лишний проход в {@code startExporter} по уже
 * занятой паре {@code storageId:dataBaseName}. Порядок при этом сохраняется.
 *
 * <p><b>Сравнение вырождается в идентичность watcher'а</b>, потому что {@link ClstWatcher} не
 * переопределяет {@code equals}. На этом держатся сразу две площадки: {@code clstWatchers.remove(binding)}
 * в {@code removeClstFolder} и {@code isActive(binding)} в обработчиках состава. Появление у watcher'а
 * собственного {@code equals} сломает обе разом и молча — два разных watcher'а на одну папку с
 * одинаковыми storageIds стали бы неразличимы.
 *
 * <p>Пустой набор означает «конфигурация по умолчанию»: экспортёр заводится с {@code storageId = null}.
 */
record WatcherBinding(ClstWatcher watcher, List<String> storageIds) {

    WatcherBinding {
        Objects.requireNonNull(watcher, "watcher must not be null");
        storageIds = storageIds == null ? List.of() : List.copyOf(new LinkedHashSet<>(storageIds));
    }

    /**
     * Возвращает идентификаторы хранилищ в виде, который принимает {@code startExporter}:
     * {@code null} для конфигурации по умолчанию вместо пустого списка.
     *
     * @return список идентификаторов или {@code null}, если набор пуст
     */
    @Nullable List<String> storageIdsOrNull() {
        return storageIds.isEmpty() ? null : storageIds;
    }
}
