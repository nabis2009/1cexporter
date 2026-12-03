package com.onec.log.server.service;

/**
 * Событие сохранения конфигурации в {@link ConfigService}: публикуется после записи {@code config.json}
 * и оповещения менеджера, чтобы поднять экспортёры с вышедшим циклом без ожидания тика ревайвала (#106).
 *
 * @param exportEnabled включён ли экспорт после применения конфигурации
 */
record ConfigSavedEvent(boolean exportEnabled) {
}
