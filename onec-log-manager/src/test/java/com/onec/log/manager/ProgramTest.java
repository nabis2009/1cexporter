package com.onec.log.manager;

import com.onec.log.core.exception.ConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Проверяет схему завершения standalone-режима внутри процесса; поведение самой JVM при SIGTERM
 * закрывает {@link ShutdownHookJvmTest}.
 */
class ProgramTest {

    private static final long JOIN_TIMEOUT_MS = 5_000;

    @Test
    @Timeout(15)
    void releasesHookOnlyAfterExportersAreClosed() throws Exception {
        ShutdownCoordinator coordinator = new ShutdownCoordinator(10, TimeUnit.SECONDS);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicBoolean releasedTooEarly = new AtomicBoolean(false);
        CountDownLatch starterEntered = new CountDownLatch(1);

        Thread main = new Thread(() -> Program.runUntilShutdown(coordinator, () -> {
            starterEntered.countDown();
            return () -> {
                sleep(300);
                closed.set(true);
            };
        }), "main-emulation");

        Thread hook = new Thread(() -> {
            coordinator.onShutdownSignal();
            releasedTooEarly.set(!closed.get());
        }, "hook-emulation");

        main.start();
        // Сигналим только после входа в starter. Иначе на зажатом по CPU раннере хук успевал бы
        // взвести запрос до проверки isStopRequested(), срабатывала бы ветка раннего выхода —
        // и тест падал бы на closed=false, проверяя не то, что заявлено.
        assertTrue(starterEntered.await(JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS),
                "starter was never entered");
        hook.start();

        main.join(JOIN_TIMEOUT_MS);
        hook.join(JOIN_TIMEOUT_MS);

        assertTrue(closed.get(), "exporters must have been closed");
        assertFalse(releasedTooEarly.get(), "hook was released before close() finished");
    }

    @Test
    void closesManagerWhenStartFails() {
        ExportersManager manager = mock(ExportersManager.class);
        ConfigurationException failure = new ConfigurationException("bad settings");
        doThrow(failure).when(manager).start();

        // Наружу уходит только успешно стартовавший менеджер, поэтому закрыть недостартовавший
        // больше некому: инвариант не должен зависеть от того, что именно успел создать start().
        assertSame(failure, assertThrows(ConfigurationException.class, () -> Program.startExporters(manager)));
        verify(manager).close();
    }

    @Test
    void returnsCloserForSuccessfullyStartedManager() {
        ExportersManager manager = mock(ExportersManager.class);

        Program.RunningExporters running = Program.startExporters(manager);
        verify(manager).start();
        verify(manager, never()).close();

        running.close();
        verify(manager).close();
    }

    @Test
    @Timeout(15)
    void skipsStartupWhenShutdownAlreadyRequested() throws Exception {
        ShutdownCoordinator coordinator = new ShutdownCoordinator(10, TimeUnit.SECONDS);
        AtomicBoolean started = new AtomicBoolean(false);

        Thread hook = coordinator.newHookThread();
        hook.start();
        // Ждём, пока хук взведёт запрос остановки: имитируем SIGTERM в окне между регистрацией
        // хука и стартом экспортёров.
        coordinator.awaitStopRequest();

        Program.runUntilShutdown(coordinator, () -> {
            started.set(true);
            return () -> { };
        });

        hook.join(JOIN_TIMEOUT_MS);
        assertFalse(started.get(), "exporters must not be started just to be stopped at once");
        assertFalse(hook.isAlive(), "hook must be released even when startup was skipped");
    }

    @Test
    @Timeout(15)
    void releasesHookWhenStartupFails() throws Exception {
        ShutdownCoordinator coordinator = new ShutdownCoordinator(10, TimeUnit.SECONDS);

        assertThrows(ConfigurationException.class,
                () -> Program.runUntilShutdown(coordinator, () -> {
                    throw new ConfigurationException("boom");
                }));

        // Иначе хук ждал бы весь свой таймаут после отказа, который уже уходит наверх.
        Thread hook = coordinator.newHookThread();
        hook.start();
        hook.join(JOIN_TIMEOUT_MS);
        assertFalse(hook.isAlive(), "hook must not wait after a failed startup");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
