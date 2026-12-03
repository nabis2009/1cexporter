package com.onec.log.manager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.manager.watch.FakeWatch;
import com.onec.log.manager.watch.FolderWatchHub;
import com.onec.log.manager.watch.FolderWatchHubs;
import com.onec.log.testkit.CapturedLog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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

    // --- #139: сбой обработки изменения не убивает наблюдение, гибель видна (ADR-0018) ---

    private static final String ONE_INFO_BASE = "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}";

    /** {@code Error}, которого у настоящего файла и обработчика не бывает: отличим от любого чужого. */
    static final class InjectedError extends Error {
        InjectedError() {
            super("injected for the test");
        }
    }

    private String infoBasePath(String uuid) {
        return tempDir.resolve(uuid).toString();
    }

    private static boolean hasError(CapturedLog log, String messagePrefix, Class<? extends Throwable> cause) {
        return log.events(Level.ERROR, messagePrefix).stream().anyMatch(e -> e.getThrowableProxy() != null
                && e.getThrowableProxy().getClassName().equals(cause.getName()));
    }

    /** T1. Пустой узел ИБ — нарушение структуры файла, а не IOOBE мимо всех перехватов. */
    @Test
    void constructor_emptyInfoBasesNode_isLogParseException() throws Exception {
        Files.writeString(lstFile, "{0,0,{}}");
        String folder = tempDir.toString();

        LogParseException e = assertThrows(LogParseException.class, () -> new ClstWatcher(folder, templates));
        assertTrue(e.getMessage().startsWith("Invalid cluster file structure"), e.getMessage());
    }

    /**
     * T2. Запись, чей путь недопустим или чей путь либо имя — блок, а не строка, пропускается с WARN;
     * остальные ИБ на месте. Раньше каждая из трёх валила конструктор, а с ним наблюдение за кластером.
     */
    @Test
    void constructor_skipsMalformedEntries_andKeepsTheRest() throws Exception {
        Files.writeString(lstFile, "{0,0,{5,"
                + "{\"uuid1\",0,0,0,0,\"DB1\"},"
                + "{\"bad\0path\",0,0,0,0,\"DB2\"},"
                + "{{},0,0,0,0,\"DB3\"},"
                + "{\"uuid4\",0,0,0,0,{}},"
                + "{\"uuid5\",0,0,0,0,\"DB5\"}}}");

        try (CapturedLog log = CapturedLog.of(ClstWatcher.class);
             ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            assertEquals(Set.of(infoBasePath("uuid1"), infoBasePath("uuid5")), watcher.getInfoBases().keySet());
            List<String> skipped = log.events(Level.WARN, "Skipping malformed info base entry").stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertEquals(3, skipped.size(), skipped::toString);
        }
    }

    /** T3. Файл с пустым узлом ИБ в живом наблюдателе: ERROR, прежний снимок, следующее изменение подхвачено. */
    @Test
    void watcher_survivesEmptyInfoBasesNode() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);

        try (CapturedLog log = CapturedLog.of(ClstWatcher.class);
             ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            Files.writeString(lstFile, "{0,0,{}}");
            await().atMost(15, SECONDS)
                    .until(() -> hasError(log, "Failed to read info bases", LogParseException.class));
            assertEquals(Set.of(infoBasePath("uuid1")), watcher.getInfoBases().keySet());

            Files.writeString(lstFile, "{0,0,{2,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"}}}");
            await().atMost(15, SECONDS).until(() -> watcher.getInfoBases().containsKey(infoBasePath("uuid2")));
            assertFalse(watcher.isWatcherDead());
        }
    }

    /** T4. {@code Error} при чтении изменения — тоже не гибель: ERROR, прежний снимок, следующее изменение подхвачено. */
    @Test
    void watcher_survivesErrorWhileReadingChange() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);
        AtomicBoolean failing = new AtomicBoolean(false);
        ClstWatcher.ClusterFileReader reader = file -> {
            if (failing.get()) {
                throw new InjectedError();
            }
            return Files.readString(file);
        };

        try (CapturedLog log = CapturedLog.of(ClstWatcher.class);
             ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates, reader)) {
            failing.set(true);
            Files.writeString(lstFile, "{0,0,{2,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"}}}");
            await().atMost(15, SECONDS)
                    .until(() -> hasError(log, "Failed to read info bases", InjectedError.class));
            assertEquals(Set.of(infoBasePath("uuid1")), watcher.getInfoBases().keySet());

            failing.set(false);
            Files.writeString(lstFile, "{0,0,{3,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"},"
                    + "{\"uuid3\",0,0,0,0,\"DB3\"}}}");
            await().atMost(15, SECONDS).until(() -> watcher.getInfoBases().containsKey(infoBasePath("uuid3")));
            assertFalse(watcher.isWatcherDead());
        }
    }

    /**
     * T5. {@code Error} одного обработчика не обрывает рассылку: второй обработчик получает обе
     * добавленные ИБ, а следующее изменение подхватывается.
     */
    @Test
    void watcher_handlerErrorDoesNotCutOffOtherHandlersAndInfoBases() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            List<String> failed = new CopyOnWriteArrayList<>();
            List<String> received = new CopyOnWriteArrayList<>();
            watcher.addInfoBaseAddedListener((path, name, dataBaseName) -> {
                failed.add(name);
                throw new InjectedError();
            });
            watcher.addInfoBaseAddedListener((path, name, dataBaseName) -> received.add(name));

            Files.writeString(lstFile, "{0,0,{3,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"},"
                    + "{\"uuid3\",0,0,0,0,\"DB3\"}}}");
            await().atMost(15, SECONDS).until(() -> received.containsAll(List.of("DB2", "DB3")));
            assertEquals(Set.of("DB2", "DB3"), Set.copyOf(failed));

            Files.writeString(lstFile, "{0,0,{4,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"},"
                    + "{\"uuid3\",0,0,0,0,\"DB3\"},{\"uuid4\",0,0,0,0,\"DB4\"}}}");
            await().atMost(15, SECONDS).until(() -> received.contains("DB4"));
            assertFalse(watcher.isWatcherDead());
        }
    }

    /**
     * T6 (#139), T27 (#161). Поток наблюдения вышел не по {@code close()} — наблюдение мёртво, и это видно вместе с
     * причиной.
     */
    @Test
    void watcher_isDeadWhenItsThreadStopsNotByClose() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);

        try (CapturedLog log = CapturedLog.of(ClstWatcher.class);
             ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            String threadName = "ClstWatcher-" + tempDir.getFileName();
            Thread thread = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().equals(threadName))
                    .findFirst()
                    .orElseThrow();

            thread.interrupt();

            String died = "Watching " + tempDir + " stopped unexpectedly";
            await().atMost(5, SECONDS).until(() -> watcher.isWatcherDead() && !log.events(Level.ERROR, died).isEmpty());
            assertTrue(hasError(log, died, InterruptedException.class), () -> log.events().toString());
        }
    }

    /** T7. {@code close()} — штатная остановка, а не гибель. */
    @Test
    void close_isNotADeathOfTheWatch() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);

        try (CapturedLog log = CapturedLog.of(ClstWatcher.class)) {
            ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates);
            watcher.close();

            assertFalse(watcher.isWatcherDead());
            assertEquals(List.of(), log.events(Level.ERROR));
        }
    }

    // --- #161: каталог кластера наблюдается через общее наблюдение за папками ---

    private static final String TWO_INFO_BASES = "{0,0,{2,{\"uuid1\",0,0,0,0,\"DB1\"},{\"uuid2\",0,0,0,0,\"DB2\"}}}";

    /** Чтение файла кластера, которое считает свои вызовы. */
    private static ClstWatcher.ClusterFileReader counting(AtomicInteger reads) {
        return file -> {
            reads.incrementAndGet();
            return Files.readString(file);
        };
    }

    /**
     * Наблюдатель на подставном общем наблюдении, у которого уже прошло перечитывание после регистрации каталога:
     * изменения файла после этого видны только через события, перерегистрацию или переполнение.
     */
    private ClstWatcher watchingOver(FolderWatchHub hub, FakeWatch watch, AtomicInteger reads) throws IOException {
        ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates, counting(reads), hub);
        FolderWatchHubs.settle(hub, watch);
        await().atMost(5, SECONDS).until(() -> reads.get() == 2);
        return watcher;
    }

    /** T28. {@code close()} — не гибель: подписка снята, общее наблюдение не закрыто, ни ERROR. */
    @Test
    void close_unsubscribes_andIsNotADeath() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);
        FakeWatch watch = new FakeWatch();
        try (CapturedLog log = CapturedLog.of(ClstWatcher.class);
             FolderWatchHub hub = FolderWatchHubs.over(watch)) {
            ClstWatcher watcher = watchingOver(hub, watch, new AtomicInteger());
            FakeWatch.FakeKey key = watch.key(tempDir);

            watcher.close();

            await().atMost(5, SECONDS).until(key::isCancelled);
            assertFalse(watcher.isWatcherDead());
            assertFalse(watch.isClosed(), "общее наблюдение принадлежит не наблюдателю кластера");
            assertEquals(List.of(), log.events(Level.ERROR));
        }
    }

    /**
     * T29. Общее наблюдение погибло: наблюдатель мёртв, ERROR «stopped unexpectedly» одной строкой с причиной — её
     * стектрейс уже записало общее наблюдение.
     */
    @Test
    void deathOfTheFolderWatch_isTheDeathOfTheWatcher() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);
        FakeWatch watch = new FakeWatch();
        try (CapturedLog log = CapturedLog.of(ClstWatcher.class);
             FolderWatchHub hub = FolderWatchHubs.over(watch);
             ClstWatcher watcher = watchingOver(hub, watch, new AtomicInteger())) {
            watch.failTake(new InjectedError());

            String died = "Watching " + tempDir + " stopped unexpectedly: " + InjectedError.class.getName();
            await().atMost(5, SECONDS).until(() -> watcher.isWatcherDead() && !log.events(Level.ERROR, died).isEmpty());
            assertEquals(1, log.events(Level.ERROR).size(), () -> log.events().toString());
            assertNull(log.events(Level.ERROR, died).getFirst().getThrowableProxy());
        }
    }

    /**
     * T30. Общее наблюдение мертво с рождения ({@code WatchService} не создался): конструктор не бросает,
     * информационные базы прочитаны из файла, наблюдатель сразу мёртв, ERROR.
     */
    @Test
    void deadFolderWatch_doesNotFailTheConstructor_butTheWatcherIsDead() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);
        try (CapturedLog log = CapturedLog.of(ClstWatcher.class);
             FolderWatchHub hub = FolderWatchHubs.failingToOpen(
                     new IOException("User limit of inotify instances reached or too many open files"));
             ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates, hub)) {
            assertEquals(Set.of(infoBasePath("uuid1")), watcher.getInfoBases().keySet());
            assertTrue(watcher.isWatcherDead(), "мёртвое наблюдение видно сразу");
            String died = "Watching " + tempDir + " stopped unexpectedly: java.io.IOException: User limit";
            assertEquals(1, log.events(Level.ERROR, died).size(), () -> log.events().toString());
        }
    }

    /**
     * T31. Ключ каталога кластера стал невалидным: перерегистрация через общее наблюдение, а после неё — перечитывание
     * файла: изменение, пришедшее без наблюдения, не теряется.
     */
    @Test
    void invalidKey_resubscribes_andRereadsTheFile() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);
        FakeWatch watch = new FakeWatch();
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        try (FolderWatchHub hub = FolderWatchHubs.over(watch);
             ClstWatcher watcher = watchingOver(hub, watch, reads)) {
            List<String> added = new CopyOnWriteArrayList<>();
            watcher.addInfoBaseAddedListener((path, name, dataBaseName) -> added.add(name));
            watch.blockRegistration(tempDir, release);
            Files.writeString(lstFile, TWO_INFO_BASES); // событий подставное наблюдение не даёт

            watch.invalidate(tempDir);
            // Перерегистрация идёт после паузы в 1 с и висит, пока тест её не отпустит.
            Thread.sleep(2_000);
            assertEquals(1, watch.registrations(tempDir).size());
            assertEquals(List.of(), added, "пока каталог не зарегистрирован заново, файл не перечитан");

            release.countDown();
            await().atMost(10, SECONDS).until(() -> added.contains("DB2"));
            assertEquals(2, watch.registrations(tempDir).size());
            assertFalse(watcher.isWatcherDead());
        } finally {
            release.countDown();
        }
    }

    /** T32. {@code OVERFLOW}: файл кластера перечитан. */
    @Test
    void overflow_rereadsTheClusterFile() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);
        FakeWatch watch = new FakeWatch();
        try (FolderWatchHub hub = FolderWatchHubs.over(watch);
             ClstWatcher watcher = watchingOver(hub, watch, new AtomicInteger())) {
            List<String> added = new CopyOnWriteArrayList<>();
            watcher.addInfoBaseAddedListener((path, name, dataBaseName) -> added.add(name));
            Files.writeString(lstFile, TWO_INFO_BASES);

            watch.overflow(tempDir);

            await().atMost(5, SECONDS).until(() -> added.contains("DB2"));
            assertFalse(watcher.isWatcherDead());
        }
    }

    /**
     * T39 (ревью р.1). Поток наблюдателя вышел не по {@code close()}: свою подписку он снимает сам — погибший
     * наблюдатель не копит сигналы на общем наблюдении, а подписка, поставленная повторной подпиской одновременно с
     * {@code close()}, на нём не остаётся.
     */
    @Test
    void deathOfTheWatcherThread_unsubscribes() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);
        FakeWatch watch = new FakeWatch();
        try (FolderWatchHub hub = FolderWatchHubs.over(watch);
             ClstWatcher watcher = watchingOver(hub, watch, new AtomicInteger())) {
            FakeWatch.FakeKey key = watch.key(tempDir);
            String threadName = "ClstWatcher-" + tempDir.getFileName();
            Thread thread = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().equals(threadName))
                    .findFirst()
                    .orElseThrow();

            thread.interrupt();

            await().atMost(5, SECONDS).until(watcher::isWatcherDead);
            await().atMost(5, SECONDS).until(key::isCancelled);
        }
    }

    /**
     * #162: сбой чтения или разбора {@code 1CV8Clst.lst} поднимает {@link ClstWatcher#isLastReadFailed()}
     * при живом наблюдателе и снимается первым же успешным чтением.
     */
    @Test
    void failedClusterRead_setsLastReadFailedAndClearsOnRecovery() throws Exception {
        Files.writeString(lstFile, ONE_INFO_BASE);
        FakeWatch watch = new FakeWatch();
        try (FolderWatchHub hub = FolderWatchHubs.over(watch);
             ClstWatcher watcher = watchingOver(hub, watch, new AtomicInteger())) {
            assertFalse(watcher.isLastReadFailed());

            // Пишем битый 1CV8Clst.lst — разбор падает, снимок сохраняется, наблюдатель жив.
            Files.writeString(lstFile, "{not-a-valid-cluster-file");
            watch.overflow(tempDir);

            await().atMost(5, SECONDS).until(watcher::isLastReadFailed);
            assertFalse(watcher.isWatcherDead(), "сбой чтения файла — не гибель наблюдателя (ADR-0018)");
            assertEquals(Set.of(infoBasePath("uuid1")), watcher.getInfoBases().keySet());

            // Чиним файл — следующее изменение снимает признак и подхватывает новую ИБ.
            Files.writeString(lstFile, TWO_INFO_BASES);
            watch.overflow(tempDir);

            await().atMost(5, SECONDS).until(() -> !watcher.isLastReadFailed());
            assertEquals(Set.of(infoBasePath("uuid1"), infoBasePath("uuid2")),
                    watcher.getInfoBases().keySet());
        }
    }
}
