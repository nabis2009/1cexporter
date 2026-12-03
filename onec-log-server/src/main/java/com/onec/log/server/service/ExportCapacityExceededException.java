package com.onec.log.server.service;

/**
 * Выгрузка отклонена: все слоты одновременных выгрузок заняты.
 *
 * <p>Отказ до первого байта, а не обрыв на середине: клиент получает честный {@code 503} с
 * {@code Retry-After}, а признак неполноты тела ({@code docs/API.md}) при этом не задействуется —
 * тело в отклонённом ответе вообще не начинается.
 *
 * @see ExportConcurrencyLimiter
 */
public class ExportCapacityExceededException extends RuntimeException {

    public ExportCapacityExceededException(String message) {
        super(message);
    }
}
