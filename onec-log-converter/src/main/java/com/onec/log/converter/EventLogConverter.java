package com.onec.log.converter;

import com.onec.log.model.BracketsNode;
import com.onec.log.model.EventLogItem;
import com.onec.log.core.CancellationToken;

import java.util.Optional;

/**
 * SPI для преобразования AST-представления события в доменную модель {@link EventLogItem}.
 *
 * <p>Конвертер отвечает за маппинг полей из {@link BracketsNode} в структурированный объект события,
 * включая парсинг дат, резолюцию референсов и валидацию данных.
 *
 * <p>Реализации должны быть thread-safe, так как метод {@link #convert} может вызываться
 * из нескольких потоков одновременно.
 *
 * <p>Реализации могут владеть ресурсами (например, {@link java.util.concurrent.ExecutorService}),
 * которые должны быть освобождены при вызове {@link #close()}.
 */
public interface EventLogConverter extends AutoCloseable {

    /**
     * Преобразует AST-узел события в доменный объект {@link EventLogItem}.
     *
     * <p>Пустой результат читатель пропускает, и курсор уходит за событие. Поэтому пустой результат —
     * только битая запись самого события и фильтр по дате. Таймаут разрешения ссылок
     * ({@link com.onec.log.core.exception.ReferenceResolutionTimeoutException}), сбой разрешения ссылок
     * ({@link com.onec.log.core.exception.ReferenceResolutionException}: не прочитался {@code .lgf},
     * поставщик ссылок бросил исключение), прерывание
     * ({@link com.onec.log.core.exception.ConversionInterruptedException}), отмена посреди разрешения
     * ссылок ({@link com.onec.log.core.exception.ConversionCancelledException}) и {@link Error} бросаются:
     * сессия кончается, и следующая перечитывает событие (ADR-0016, ADR-0017). Отмена важнее сбоя и
     * таймаута разрешения ссылок, но не {@link Error}: события, собранного из ответов, которые отмена
     * оборвала, нет.
     *
     * @param node AST-узел, содержащий распарсенные поля события (минимум 17 полей)
     * @param fileName имя файла, из которого прочитано событие (для трассировки)
     * @param endPosition позиция конца события в файле (для cursor state)
     * @param lgfEndPosition позиция конца соответствующих референсов в .lgf файле
     * @param cancellationToken токен для проверки отмены операции
     * @return {@link Optional} с {@link EventLogItem}, или {@link Optional#empty()},
     *         если событие не может быть преобразовано (недостаточно полей, некорректный формат,
     *         дата события раньше skip threshold)
     */
    Optional<EventLogItem> convert(BracketsNode node, String fileName, long endPosition, long lgfEndPosition, CancellationToken cancellationToken);

    /**
     * Освобождает ресурсы, связанные с конвертером.
     *
     * <p>По умолчанию не выполняет никаких действий для обратной совместимости.
     */
    @Override
    default void close() {}
}
