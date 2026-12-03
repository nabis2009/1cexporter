package com.onec.log.server.service;

import java.util.Objects;

/**
 * Событие сохранения хранилища в {@link StorageService}: публикуется после записи на диск и снятия
 * файлового замка, чтобы снять паузы повторной попытки у экспортёров этого хранилища (#106).
 *
 * @param storageId идентификатор сохранённого хранилища
 */
record StorageSavedEvent(String storageId) {

    StorageSavedEvent {
        Objects.requireNonNull(storageId, "storageId must not be null");
    }
}
