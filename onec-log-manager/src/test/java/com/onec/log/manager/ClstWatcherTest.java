package com.onec.log.manager;

import com.onec.log.core.exception.LogFileNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ClstWatcherTest {

    @TempDir
    Path tempDir;

    private Path lstFile;
    private List<TemplateItem> templates;

    @BeforeEach
    void setUp() {
        lstFile = tempDir.resolve("1CV8Clst.lst");
        templates = new ArrayList<>();
        templates.add(new TemplateItem(".*", "[IBNAME]"));
    }

    @Test
    void testConstructor_FileNotExists_ThrowsException() {
        String folderPath = tempDir.toString();
        assertThrows(LogFileNotFoundException.class, () -> new ClstWatcher(folderPath, templates));
    }

    @Test
    void testConstructor_ValidFile_InitializesCorrectly() throws Exception {
        Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            assertNotNull(watcher.getInfoBases());
            assertEquals(1, watcher.getInfoBases().size());
            String expectedPath = tempDir.resolve("uuid1").toString();
            assertTrue(watcher.getInfoBases().containsKey(expectedPath));
            assertEquals("DB1", watcher.getInfoBases().get(expectedPath).name());
        }
    }

    /**
     * Атомарная замена файла (запись во временный + rename) — штатный способ обновления
     * {@code 1CV8Clst.lst}. На inotify (Linux) она порождает не ENTRY_MODIFY, а IN_MOVED_TO,
     * то есть ENTRY_CREATE, и при регистрации одного лишь ENTRY_MODIFY не отслеживалась.
     *
     * <p><b>Ограничение теста:</b> на macOS {@code FileSystems.getDefault().newWatchService()} —
     * это {@code PollingWatchService}, который синтезирует события сравнением mtime и выдаёт на
     * замену ENTRY_MODIFY. Там тест проходит при любой регистрации и различающей силы не имеет;
     * отличать исправленный код от исходного он будет только на Linux-CI.
     */
    @Test
    void watcher_detectsAtomicReplace() throws Exception {
        Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            Path temp = tempDir.resolve("1CV8Clst.lst.tmp");
            Files.writeString(temp, "{0,0,{1,{\"uuid2\",0,0,0,0,\"DB2\"}}}");
            Files.move(temp, lstFile, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);

            String expectedPath = tempDir.resolve("uuid2").toString();
            await().atMost(5, SECONDS).until(() -> watcher.getInfoBases().containsKey(expectedPath));
        }
    }

    /**
     * Быстрая последовательность «пустое содержимое → полное» не должна приводить к удалениям:
     * это окно атомарной замены, а не удаление всех информационных баз.
     *
     * <p><b>Различающая сила теста ограничена платформой.</b> Окно частичного чтения измеряется
     * миллисекундами, а на macOS {@code WatchService} — это {@code PollingWatchService} с шагом
     * около 1.8 с: промежуточное состояние он физически не успевает увидеть, поэтому здесь тест
     * проходит и без защиты от пустого снапшота (проверено саботажем). Отличать исправленный код
     * от исходного он будет только на Linux-CI с inotify, где событие приходит немедленно.
     *
     * <p>Держать файл пустым дольше интервала опроса нельзя: тогда это уже не окно замены, а
     * настоящее удаление, и применить снапшот — правильное поведение
     * (см. {@link #watcher_appliesGenuinelyEmptySnapshot()}).
     */
    @Test
    void watcher_ignoresEmptySnapshotOverNonEmpty() throws Exception {
        Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            ClstWatcher.InfoBaseDeletedHandler deletedHandler = mock(ClstWatcher.InfoBaseDeletedHandler.class);
            watcher.addInfoBaseDeletedListener(deletedHandler);

            // Обрывок, который разбирается успешно, но не содержит ни одной ИБ, — и тут же
            // возвращаем целое содержимое, имитируя завершение атомарной замены.
            Files.writeString(lstFile, "{0,0,{0}}");
            Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

            // Ждём наблюдаемого результата, а не фиксированной паузы: watcher должен отработать
            // событие и оставить прежний снапшот. Появление второй ИБ — маркер того, что цикл
            // watcher'а жив и событие обработано.
            Files.writeString(lstFile,
                    "{0,0,{2,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"}}}");
            String marker = tempDir.resolve("uuid2").toString();
            await().atMost(15, SECONDS).until(() -> watcher.getInfoBases().containsKey(marker));

            assertTrue(watcher.getInfoBases().containsKey(tempDir.resolve("uuid1").toString()),
                    "исходная ИБ не должна была пропасть из-за частичного чтения");
            verify(deletedHandler, never()).handle(anyString(), anyString(), anyString());
        }
    }

    /**
     * Обратная сторона защиты от частичного чтения: настоящее удаление последней информационной
     * базы обязано примениться. Пока пустой снапшот отбрасывался безусловно, экспортёр жил бы до
     * перезапуска менеджера, а в лог бесконечно капало бы одно и то же предупреждение.
     */
    @Test
    void watcher_appliesGenuinelyEmptySnapshot() throws Exception {
        Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            ClstWatcher.InfoBaseDeletedHandler deletedHandler = mock(ClstWatcher.InfoBaseDeletedHandler.class);
            watcher.addInfoBaseDeletedListener(deletedHandler);

            // Файл остаётся пустым — это не окно замены, а реальное удаление
            Files.writeString(lstFile, "{0,0,{0}}");

            await().atMost(15, SECONDS).until(() -> watcher.getInfoBases().isEmpty());
            verify(deletedHandler, timeout(5000)).handle(
                    tempDir.resolve("uuid1").toString(), "DB1", "DB1");
        }
    }

    @Test
    void watcher_isAliveUntilFolderDisappears() throws Exception {
        Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            assertFalse(watcher.isWatcherDead(), "свежий watcher не может быть мёртвым");
        }
    }

    @Test
    void testWatcher_DetectsChanges_AndFiresEvents() throws Exception {
        Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            ClstWatcher.InfoBaseAddedHandler addedHandler = mock(ClstWatcher.InfoBaseAddedHandler.class);
            ClstWatcher.InfoBaseDeletedHandler deletedHandler = mock(ClstWatcher.InfoBaseDeletedHandler.class);
            watcher.addInfoBaseAddedListener(addedHandler);
            watcher.addInfoBaseDeletedListener(deletedHandler);

            // Update file: DB1 removed, DB2 added
            Files.writeString(lstFile, "{0,0,{1,{\"uuid2\",0,0,0,0,\"DB2\"}}}");

            // Wait for watcher (up to 5 seconds)
            String expectedAddedPath = tempDir.resolve("uuid2").toString();
            await().atMost(5, SECONDS).until(() -> watcher.getInfoBases().containsKey(expectedAddedPath));

            verify(addedHandler, atLeastOnce()).handle(expectedAddedPath, "DB2", "DB2");
            verify(deletedHandler, atLeastOnce()).handle(tempDir.resolve("uuid1").toString(), "DB1", "DB1");
        }
    }
}
