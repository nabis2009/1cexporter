package com.onec.log.manager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Рукопожатие между обработчиком сигнала завершения и главным потоком standalone-режима.
 *
 * <p>Обработчик shutdown-хука не может просто попросить главный поток остановиться и вернуться:
 * JVM завершает процесс, как только отработали <em>все</em> хуки, не дожидаясь non-daemon потоков.
 * Главный поток в этот момент находится внутри {@link ExportersManager#stop()} — до 35 с по
 * умолчанию — и обрыв на середине означает недописанные батчи и непродвинутый курсор, то есть
 * повторную обработку событий после рестарта.
 *
 * <p>Поэтому хук ждёт главный поток: {@link #onShutdownSignal()} сначала взводит запрос остановки,
 * а затем блокируется до {@link #markStopped()}. Ожидание ограничено бюджетом остановки менеджера
 * плюс небольшой запас — вечно висящий хук превратил бы SIGTERM в зависание, которое снаружи
 * лечится только SIGKILL.
 *
 * <p>Взаимной блокировки нет: главный поток никогда не ждёт хук. Обратный порядок — когда сигнал
 * приходит уже после нормального завершения {@code run()} — тоже безопасен: обе защёлки к этому
 * моменту опущены, и хук возвращается немедленно.
 *
 * <p>Внешние ограничения времени этот класс не отменяет: {@code docker stop -t}, systemd
 * {@code TimeoutStopSec} и подобные пришлют SIGKILL по своему расписанию. Их значения должны быть
 * не меньше бюджета остановки, иначе graceful shutdown всё равно будет обрываться.
 *
 * <p>{@code onec-log-server} эту координацию не использует — там менеджер останавливает Spring
 * через {@code SmartLifecycle}, — но от той же проблемы не свободен: у Spring свой лимит на фазу
 * остановки ({@code spring.lifecycle.timeout-per-shutdown-phase}, по умолчанию 30 с), и он тоже
 * должен перекрывать бюджет {@link ExportersManager#stop()}. В поставке сервера это значение
 * задано явно, см. {@code application.properties}.
 */
final class ShutdownCoordinator {

    private static final Logger logger = LoggerFactory.getLogger(ShutdownCoordinator.class);

    /**
     * Запас поверх бюджета остановки экспортёров: закрытие watcher'ов, очистка карт, логирование.
     * Влияет только на верхнюю границу ожидания — в штатном сценарии хук просыпается сразу после
     * {@link #markStopped()}.
     *
     * <p>Держать согласованным с {@code LifecycleTimeoutEnvironmentPostProcessor.MARGIN_SEC} из
     * стартера: та же величина считает тот же запас для Spring-пути. Общего дома у констант нет —
     * менеджер про стартер не знает, — поэтому связь держится на этой ссылке.
     */
    private static final long HOOK_MARGIN_SEC = 5;

    private static final String HOOK_THREAD_NAME = "onec-log-shutdown";

    private final CountDownLatch stopRequested = new CountDownLatch(1);
    private final CountDownLatch stopCompleted = new CountDownLatch(1);
    private final long hookTimeout;
    private final TimeUnit hookTimeoutUnit;

    ShutdownCoordinator(long hookTimeout, TimeUnit hookTimeoutUnit) {
        this.hookTimeout = hookTimeout;
        this.hookTimeoutUnit = hookTimeoutUnit;
    }

    /**
     * Строит координатор с ожиданием по бюджету остановки менеджера.
     *
     * @param configuration конфигурация, из которой берутся таймауты graceful и force
     * @return координатор, чей хук ждёт graceful + force + {@value #HOOK_MARGIN_SEC} с
     */
    static ShutdownCoordinator forConfiguration(Configuration configuration) {
        long budgetSec = (long) configuration.getShutdownGracefulTimeoutSec()
                + configuration.getShutdownForceTimeoutSec()
                + HOOK_MARGIN_SEC;
        // Configuration таймауты не валидирует: отрицательные значения из yml дали бы неположительное
        // ожидание, await вернулся бы сразу — и хук снова стал бы фиктивным, ровно как до фикса.
        return new ShutdownCoordinator(Math.max(HOOK_MARGIN_SEC, budgetSec), TimeUnit.SECONDS);
    }

    /** Регистрирует хук в JVM. Вызывается один раз при старте standalone-процесса. */
    void register() {
        Runtime.getRuntime().addShutdownHook(newHookThread());
    }

    /** @return поток хука, ещё не запущенный; отдельный метод нужен тестам */
    Thread newHookThread() {
        return new Thread(this::onShutdownSignal, HOOK_THREAD_NAME);
    }

    /**
     * Тело хука: просит главный поток остановиться и дожидается, пока тот закончит.
     *
     * <p>Прерывание не пробрасывается — исключение из хука обрывает его молча, без внятного
     * сообщения в логе; флаг прерывания восстанавливается.
     */
    void onShutdownSignal() {
        logger.info("Shutdown signal received, waiting up to {} {} for exporters to stop...",
                hookTimeout, unitName());
        stopRequested.countDown();
        try {
            if (!stopCompleted.await(hookTimeout, hookTimeoutUnit)) {
                logger.warn("Exporters did not stop within {} {}; exiting with work possibly unfinished."
                                + " Cursor may lag behind delivered events.",
                        hookTimeout, unitName());
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            logger.warn("Shutdown hook interrupted while waiting for exporters to stop");
        }
    }

    /**
     * Блокирует главный поток до сигнала завершения.
     *
     * @throws InterruptedException если главный поток прерван
     */
    void awaitStopRequest() throws InterruptedException {
        stopRequested.await();
    }

    /** @return {@code true}, если сигнал завершения уже пришёл — например, до старта экспортёров */
    boolean isStopRequested() {
        return stopRequested.getCount() == 0;
    }

    /** Сообщает хуку, что менеджер закрыт и процесс можно завершать. Идемпотентен. */
    void markStopped() {
        stopCompleted.countDown();
    }

    /** @apiNote для тестов: верхняя граница ожидания хука, приведённая к секундам */
    long hookTimeoutSeconds() {
        return hookTimeoutUnit.toSeconds(hookTimeout);
    }

    private String unitName() {
        return hookTimeoutUnit.name().toLowerCase(Locale.ROOT);
    }
}
