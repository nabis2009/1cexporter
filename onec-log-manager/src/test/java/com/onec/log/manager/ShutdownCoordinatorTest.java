package com.onec.log.manager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Проверяет главный инвариант standalone-завершения: поток хука не возвращается (а значит, JVM не
 * завершает процесс), пока главный поток не закрыл менеджер.
 */
class ShutdownCoordinatorTest {

    private static final long JOIN_TIMEOUT_MS = 5_000;

    @Test
    @Timeout(15)
    void hookWaitsUntilStopCompleted() throws Exception {
        ShutdownCoordinator coordinator = new ShutdownCoordinator(10, TimeUnit.SECONDS);
        Thread hook = coordinator.newHookThread();

        hook.start();
        coordinator.awaitStopRequest();

        // Хук уже получил сигнал и передал его дальше, но обязан ждать: главный поток в этот
        // момент только начинает stop().
        hook.join(200);
        assertTrue(hook.isAlive(), "hook must not return before the manager is closed");

        coordinator.markStopped();
        hook.join(JOIN_TIMEOUT_MS);
        assertFalse(hook.isAlive(), "hook must return once stop has completed");
    }

    @Test
    @Timeout(15)
    void hookRunsFullHandshakeWithMainThread() throws Exception {
        ShutdownCoordinator coordinator = new ShutdownCoordinator(10, TimeUnit.SECONDS);
        AtomicBoolean stopFinished = new AtomicBoolean(false);
        AtomicBoolean hookSawUnfinishedStop = new AtomicBoolean(false);
        CountDownLatch mainDone = new CountDownLatch(1);

        // Главный поток: ждёт сигнал, «закрывает» менеджер, только потом отпускает хук.
        Thread main = new Thread(() -> {
            try {
                coordinator.awaitStopRequest();
                Thread.sleep(300);
                stopFinished.set(true);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } finally {
                coordinator.markStopped();
                mainDone.countDown();
            }
        }, "main-emulation");

        Thread hook = new Thread(() -> {
            coordinator.onShutdownSignal();
            hookSawUnfinishedStop.set(!stopFinished.get());
        }, "hook-emulation");

        main.start();
        hook.start();

        assertTrue(mainDone.await(JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS));
        hook.join(JOIN_TIMEOUT_MS);
        main.join(JOIN_TIMEOUT_MS);

        assertTrue(stopFinished.get(), "main thread must have completed stop");
        assertFalse(hookSawUnfinishedStop.get(), "hook returned before stop finished");
    }

    @Test
    @Timeout(15)
    void hookGivesUpAfterTimeoutWhenStopHangs() throws Exception {
        ShutdownCoordinator coordinator = new ShutdownCoordinator(150, TimeUnit.MILLISECONDS);
        Thread hook = coordinator.newHookThread();

        long startNanos = System.nanoTime();
        hook.start();
        hook.join(JOIN_TIMEOUT_MS);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        // markStopped не вызывается вовсе: зависший stop() не должен превращать SIGTERM
        // в вечное ожидание.
        assertFalse(hook.isAlive(), "hook must not block forever when stop hangs");
        assertTrue(elapsedMs >= 150, "hook returned too early: " + elapsedMs + " ms");
    }

    @Test
    @Timeout(15)
    void hookReturnsImmediatelyWhenStopAlreadyCompleted() throws Exception {
        // Сигнал пришёл уже после нормального завершения run() — обе защёлки опущены.
        ShutdownCoordinator coordinator = new ShutdownCoordinator(1, TimeUnit.HOURS);
        coordinator.markStopped();

        Thread hook = coordinator.newHookThread();
        hook.start();
        hook.join(JOIN_TIMEOUT_MS);

        assertFalse(hook.isAlive(), "hook must not wait when stop has already completed");
    }

    @Test
    void hookTimeoutCoversManagerShutdownBudget() {
        Configuration configuration = new Configuration();
        configuration.setShutdownGracefulTimeoutSec(30);
        configuration.setShutdownForceTimeoutSec(5);

        ShutdownCoordinator coordinator = ShutdownCoordinator.forConfiguration(configuration);

        // Запас поверх бюджета остановки — часть контракта, поэтому значение точное: «больше 35»
        // прошло бы и при запасе в секунду, которого не хватит на закрытие watcher'ов.
        assertEquals(40, coordinator.hookTimeoutSeconds());
    }

    @Test
    void hookTimeoutStaysPositiveOnDegenerateConfiguration() {
        // Configuration таймауты не валидирует. Неположительное ожидание вернуло бы await сразу,
        // то есть вернуло бы ровно тот фиктивный хук, который тут и чинится.
        Configuration configuration = new Configuration();
        configuration.setShutdownGracefulTimeoutSec(-30);
        configuration.setShutdownForceTimeoutSec(-5);

        ShutdownCoordinator coordinator = ShutdownCoordinator.forConfiguration(configuration);

        assertTrue(coordinator.hookTimeoutSeconds() > 0,
                "hook timeout must stay positive, got " + coordinator.hookTimeoutSeconds());
    }
}
