package com.onec.log.manager;

import java.util.concurrent.TimeUnit;

/**
 * Дочерний процесс для {@link ShutdownHookJvmTest}: запускает боевую схему завершения
 * ({@link Program#runUntilShutdown}) в отдельной JVM, чтобы проверить её поведение при реальном
 * SIGTERM.
 *
 * <p>Подменяется только сам менеджер: интерес представляет не {@code ExportersManager}, а то,
 * дожидается ли JVM его закрытия. Заглушка тратит на закрытие {@value #STOP_DURATION_MS} мс и
 * печатает маркер — тест читает stdout и делает вывод, был ли процесс убит на середине.
 */
public final class ShutdownHookProbe {

    static final String STARTED = "probe-started";
    static final String STOP_COMPLETED = "probe-stop-completed";

    static final long STOP_DURATION_MS = 1_000;

    private ShutdownHookProbe() {
    }

    public static void main(String[] args) {
        ShutdownCoordinator shutdown = new ShutdownCoordinator(30, TimeUnit.SECONDS);
        shutdown.register();

        Program.runUntilShutdown(shutdown, () -> {
            say(STARTED);
            return ShutdownHookProbe::stopSlowly;
        });
    }

    /** Заглушка {@code ExportersManager.close()}: долгая остановка, о завершении которой слышно. */
    private static void stopSlowly() {
        try {
            Thread.sleep(STOP_DURATION_MS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        // Маркер печатается внутри close(), то есть до markStopped(): к моменту, когда JVM
        // получит право завершиться, он уже в файле.
        say(STOP_COMPLETED);
    }

    private static void say(String marker) {
        System.out.println(marker);
        System.out.flush();
    }
}
