package com.onec.log.testkit;

/**
 * Удаление файла, который читатель держит открытым: удалённый посреди чтения {@code .lgp} дочитывается через
 * дескриптор (#161, #163).
 */
public final class ReadFileDeletion {

    /**
     * Сколько ждать после удаления файла, чтобы наблюдатель удаления, будь он у читателя, успел его освободить:
     * inotify сообщает сразу, опрос на macOS — раз в 2 с.
     */
    public static final long NOTICE_MS = 3_000;

    private ReadFileDeletion() {
        throw new UnsupportedOperationException("Utility class");
    }
}
