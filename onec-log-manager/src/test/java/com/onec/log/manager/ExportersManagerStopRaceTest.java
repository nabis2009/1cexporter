package com.onec.log.manager;

import com.onec.log.core.EventLogWriter;
import com.onec.log.manager.watch.FolderWatchHub;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Регрессионный тест #107: {@code stop()} не должен ждать {@code shutdown-graceful-timeout-sec},
 * если цикл экспортёра уже прошёл проверку {@code !shutdownToken.get()}, но ещё не зарегистрировал
 * свой {@code sessionToken} в {@code sessionTokens}.
 */
@DisplayName("ExportersManager.stop() во время старта сессии (#107)")
class ExportersManagerStopRaceTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("stop() немедленно завершается, если сессия попала в окно до регистрации sessionToken")
    void stopDoesNotWaitForGracefulTimeoutWhenSessionStartsDuringShutdown() throws Exception {
        Path logFolder = Files.createDirectories(tempDir.resolve("1Cv8Log"));
        MockLogFileGenerator.generateLgfFile(logFolder.resolve("1Cv8.lgf"));
        MockLogFileGenerator.generateLgpFile(logFolder.resolve("20260925000000.lgp"), 5);

        Configuration config = new Configuration();
        config.setEnabled(true);
        config.setMaxConcurrentExporters(1);
        config.setPortion(5);
        config.setReadingTimeout(5);
        config.setShutdownGracefulTimeoutSec(15);
        config.setShutdownForceTimeoutSec(2);

        AtomicInteger storageCreations = new AtomicInteger();
        StorageFactory slowFactory = _ -> {
            storageCreations.incrementAndGet();
            EventLogWriter hungWriter = mock(EventLogWriter.class);
            when(hungWriter.writeEventLogDataAsync(anyList())).thenReturn(new CompletableFuture<>());
            return hungWriter;
        };

        CountDownLatch inHook = new CountDownLatch(1);
        CountDownLatch releaseHook = new CountDownLatch(1);

        ExportersManager manager = new ExportersManager(config, slowFactory);
        manager.setBeforeSessionHook(() -> {
            inHook.countDown();
            try {
                releaseHook.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });

        manager.start();
        try {
            assertTrue(manager.addDirectExporter(tempDir.toString(), "DB1"));
            assertTrue(inHook.await(5, TimeUnit.SECONDS), "цикл должен дойти до окна перед регистрацией sessionToken");

            CompletableFuture<Void> stopping = CompletableFuture.runAsync(manager::stop);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !manager.isRunning());
            // Даём stop() пройти обход runExporters и sessionTokens и встать на awaitTermination.
            Thread.sleep(100);

            releaseHook.countDown();

            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> stopping.get(3, TimeUnit.SECONDS),
                    "stop() не должен ждать shutdown-graceful-timeout-sec (15 с) из-за опоздавшей сессии");
            assertEquals(0, storageCreations.get(),
                    "сессия, опоздавшая к stop(), не должна даже создавать хранилище");
        } finally {
            releaseHook.countDown();
            manager.stop();
        }
    }

    /**
     * Регрессионный тест #164: {@code addClstFolder} одновременно со {@code stop()} не должен
     * оставлять созданный {@link ClstWatcher} незакрытым.
     */
    @Test
    @DisplayName("addClstFolder одновременно со stop() закрывает созданный ClstWatcher и не оставляет его в реестре (#164)")
    void addClstFolderRacingWithStopClosesCreatedWatcher() throws Exception {
        Path clstDir = Files.createDirectories(tempDir.resolve("cluster"));
        Files.writeString(clstDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        Configuration config = new Configuration();
        config.setEnabled(true);
        config.setMaxConcurrentExporters(1);
        config.setShutdownGracefulTimeoutSec(2);
        config.setShutdownForceTimeoutSec(1);

        CountDownLatch inNewWatcher = new CountDownLatch(1);
        CountDownLatch releaseNewWatcher = new CountDownLatch(1);
        AtomicReference<ClstWatcher> createdWatcher = new AtomicReference<>();

        ExportersManager manager = new ExportersManager(config, _ -> mock(EventLogWriter.class)) {
            @Override
            ClstWatcher newClstWatcher(ClstFolder clstFolder, FolderWatchHub watch) throws IOException {
                ClstWatcher watcher = super.newClstWatcher(clstFolder, watch);
                createdWatcher.set(watcher);
                inNewWatcher.countDown();
                try {
                    releaseNewWatcher.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return watcher;
            }
        };

        manager.start();
        try {
            ClstFolder folder = new ClstFolder();
            folder.setFolder(clstDir.toString());
            folder.setTemplates(List.of(new TemplateItem(".*", "[IBNAME]")));

            AtomicReference<Throwable> addError = new AtomicReference<>();
            CompletableFuture<Void> adding = CompletableFuture.runAsync(() -> {
                try {
                    manager.addClstFolder(folder, null, "reg-race");
                } catch (Throwable t) {
                    addError.set(t);
                }
            });

            assertTrue(inNewWatcher.await(5, TimeUnit.SECONDS),
                    "addClstFolder должен создать ClstWatcher под watcherLock (addError=" + addError.get() + ")");

            CompletableFuture<Void> stopping = CompletableFuture.runAsync(manager::stop);
            await().atMost(5, TimeUnit.SECONDS).until(() -> !manager.isRunning());
            // Даём stop() пройти до watcherLock.
            Thread.sleep(100);

            releaseNewWatcher.countDown();

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                adding.get(5, TimeUnit.SECONDS);
                stopping.get(5, TimeUnit.SECONDS);
            });

            ClstWatcher watcher = createdWatcher.get();
            assertNotNull(watcher, "предпосылка: ClstWatcher был создан");
            assertTrue(watcher.isClosed(), "созданный во время stop() ClstWatcher обязан быть закрыт и его поток остановлен");
            assertInstanceOf(IllegalStateException.class, addError.get(),
                    "addClstFolder, застигнутый stop(), должен завершиться IllegalStateException");
            assertFalse(manager.hasClstFolder("reg-race"),
                    "остановленный менеджер не должен хранить тег наблюдателя");
        } finally {
            releaseNewWatcher.countDown();
            manager.stop();
        }
    }
}
