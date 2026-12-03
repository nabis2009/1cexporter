package com.onec.log.server.service;

/**
 * Выгрузка прекращена по запросу отмены, не дойдя до конца выборки.
 *
 * <p>Отдельный тип, а не {@code return}: вызывающий обязан отличить прекращённую выгрузку от
 * завершённой, иначе он допишет терминатор (закроет JSON-массив) и оборванное тело станет
 * неотличимо от полного. Тихий выход из цикла такую ошибку сделал бы незаметной, брошенное
 * исключение — нет.
 *
 * @see EventLogSearchService#exportBatched
 */
public class ExportCancelledException extends RuntimeException {

    public ExportCancelledException(String message) {
        super(message);
    }
}
