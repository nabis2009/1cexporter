package com.onec.log.manager;

import com.onec.log.core.util.UncaughtExceptionLogging;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Supplier;

public class Program {

    private static final Logger logger = LoggerFactory.getLogger(Program.class);

    /**
     * Запущенные экспортёры с точки зрения жизненного цикла процесса.
     *
     * <p>Сужает {@link AutoCloseable} до непроверяемого {@code close()} и служит швом: боевой путь
     * подставляет сюда {@link ExportersManager}, регрессионный тест — заглушку, благодаря чему
     * {@link #runUntilShutdown} проверяется тот же самый, а не его копия в тесте.
     */
    @FunctionalInterface
    interface RunningExporters extends AutoCloseable {
        @Override
        void close();
    }

    public static void main(String[] args) {
        UncaughtExceptionLogging.installDefaultHandler();
        try {
            run();
        } catch (Exception e) {
            logger.error("Application failed", e);
            System.exit(1);
        }
    }

    private static void run() {
        Configuration configuration = ConfigurationLoader.load();
        logger.info("Loaded configuration: {}", configuration);

        // Хук не просто взводит защёлку, но и дожидается закрытия менеджера — иначе JVM
        // завершилась бы сразу после возврата из хука, оборвав graceful shutdown. См.
        // ShutdownCoordinator.
        ShutdownCoordinator shutdown = ShutdownCoordinator.forConfiguration(configuration);
        shutdown.register();

        runUntilShutdown(shutdown, () -> startExporters(new ExportersManager(configuration)));
    }

    /**
     * Запускает менеджер, закрывая его, если старт не удался.
     *
     * <p>Сегодня {@link ExportersManager#start()} бросает только из валидации настроек, до создания
     * каких-либо ресурсов, — но инвариант «созданное закрывается» не должен держаться на этой
     * детали: наружу уходит лишь успешно стартовавший менеджер, и закрыть его иначе было бы некому.
     *
     * <p>{@link Error} намеренно не перехватывается: на {@code OutOfMemoryError} в момент старта
     * закрывать нечем и незачем — процесс всё равно не жилец, а попытка дренажа только отсрочит
     * его смерть.
     *
     * @param manager созданный, но ещё не запущенный менеджер
     * @return закрывалка запущенного менеджера
     */
    static RunningExporters startExporters(ExportersManager manager) {
        try {
            manager.start();
        } catch (RuntimeException e) {
            manager.close();
            throw e;
        }
        return manager::close;
    }

    /**
     * Держит процесс живым до сигнала завершения и закрывает экспортёры до того, как JVM позволят
     * умереть.
     *
     * <p>Порядок в конце не косметический: {@link ShutdownCoordinator#markStopped()} снимается
     * последним, уже после закрытия экспортёров и последней строки в логе. Хук ждёт именно эту
     * отметку, а как только он вернулся, JVM вправе завершить процесс на любой следующей
     * инструкции — включая недописанный `Application stopped`.
     *
     * @param shutdown координатор, чей хук уже зарегистрирован
     * @param starter создаёт и запускает экспортёры; исключение отсюда уходит наверх
     */
    static void runUntilShutdown(ShutdownCoordinator shutdown, Supplier<RunningExporters> starter) {
        try {
            if (shutdown.isStopRequested()) {
                // Сигнал успел прийти между регистрацией хука и стартом: поднимать экспортёры,
                // чтобы тут же их погасить, незачем.
                logger.info("Shutdown requested before startup, exporters will not be started.");
                return;
            }

            try (RunningExporters _ = starter.get()) {
                shutdown.awaitStopRequest();
                logger.info("Stopping exporters...");
            }
            logger.info("Application stopped.");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            logger.info("Application interrupted.");
        } finally {
            // Отпускаем хук на любом пути, включая отказ starter'а: иначе он выждал бы весь
            // таймаут впустую. Об успехе при этом не сообщаем — на пути отказа последнее слово
            // остаётся за "Application failed".
            shutdown.markStopped();
        }
    }
}
