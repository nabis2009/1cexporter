package com.onec.log.server.health;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * База для health-индикаторов storage-клиентов: проверка идёт в фоне, {@code health()} отдаёт
 * последний снимок.
 *
 * <p>Раньше {@code health()} был {@code synchronized} и выполнял проверку синхронно, без таймаута.
 * {@code /actuator/health/**} открыт {@code permitAll}, поэтому недоступный бэкенд подвешивал каждую
 * пробу, а {@code synchronized} их ещё и сериализовал — под liveness-пробами это self-DoS.
 *
 * <p>Три вещи, без которых схема не работает:
 *
 * <ol>
 *   <li><b>Бюджетом накрыты и создание клиента, и сама проверка.</b> Блокируется не только
 *       {@code doHealthCheck}: {@code createClient} у ClickHouse идёт в {@code DriverManager}, у
 *       ES/OS делает реальный {@code HEAD /} по узлам. Обе стадии выполняются в одной задаче.</li>
 *   <li><b>Просрочка обрабатывается пропуском цикла, а не {@code cancel(true)}.</b> Прерывание не
 *       выводит поток из блокирующего сокета, поэтому отменённые задачи копились бы. Пока
 *       предыдущая проверка в полёте, следующий цикл пропускается; зависшую задачу ограничивают
 *       таймауты самого клиента (пул ClickHouse, request config ES/OS).</li>
 *   <li><b>Снимок пишет только поток планировщика по результату {@code Future.get}.</b> Если бы
 *       снимок писала сама задача, зависшая проверка, завершившись, перезаписала бы актуальный
 *       {@code DOWN(timeout)} своим устаревшим {@code UP} и обновила бы {@code lastUpdate} —
 *       health выглядел бы одновременно свежим и здоровым, то есть хуже исходного дефекта, где он
 *       хотя бы честно висел. Отдельный счётчик поколений для этого не нужен: результат
 *       просроченной задачи никто не читает, потому что её {@code Future} остаётся в том витке
 *       обновления, который уже завершился.</li>
 * </ol>
 *
 * <p>Планировщик — на экземпляр, а не общий: зависший ClickHouse не должен замораживать проверки
 * ES и OS.
 *
 * @param <T> тип клиента хранилища
 */
abstract class AbstractClientHealthIndicator<T> implements HealthIndicator {

    protected final Logger log = LoggerFactory.getLogger(getClass());

    private static final String DETAIL_ERROR = "error";
    private static final long SHUTDOWN_TIMEOUT_SEC = 5;

    private final long healthCheckTimeoutSec;
    private final long refreshIntervalSec;

    private final AtomicReference<Health> snapshot = new AtomicReference<>(
            Health.unknown().withDetail("reason", "health check has not run yet").build());
    private volatile Instant lastUpdate = Instant.EPOCH;
    private final AtomicBoolean inFlight = new AtomicBoolean();

    private ScheduledExecutorService scheduler;
    private ExecutorService worker;

    /** Трогается только потоком worker'а; volatile — ради видимости при пересоздании потока. */
    private volatile T client;

    protected AbstractClientHealthIndicator(long healthCheckTimeoutSec, long refreshIntervalSec) {
        this.healthCheckTimeoutSec = healthCheckTimeoutSec;
        this.refreshIntervalSec = refreshIntervalSec;
    }

    /**
     * Запускает фоновое обновление.
     *
     * <p>Отдельно от конструктора намеренно: поля подкласса на момент {@code super()} ещё не
     * инициализированы, а первый рефреш зовёт {@link #createClient()}, который на них смотрит.
     * Раньше по той же причине {@code initializeClient()} вызывался в конце конструктора подкласса —
     * из-за чего недоступный бэкенд тормозил подъём контекста.
     */
    @PostConstruct
    public void start() {
        this.scheduler = Executors.newSingleThreadScheduledExecutor(namedDaemonFactory("-health-refresh"));
        this.worker = Executors.newSingleThreadExecutor(namedDaemonFactory("-health-probe"));
        this.scheduler.scheduleWithFixedDelay(this::refresh, 0, refreshIntervalSec, TimeUnit.SECONDS);
    }

    @Override
    public Health health() {
        Health current = snapshot.get();
        return Health.status(current.getStatus())
                .withDetails(current.getDetails())
                .withDetail("lastUpdateSeconds", Duration.between(lastUpdate, Instant.now()).toSeconds())
                .build();
    }

    @PreDestroy
    public void cleanup() {
        shutdownQuietly(scheduler);
        shutdownQuietly(worker);
        T c = this.client;
        if (c != null) {
            if (log.isInfoEnabled()) {
                log.info("Closing {} health indicator client", storageName());
            }
            closeClientSafely(c);
            this.client = null;
        }
    }

    /**
     * Один виток обновления; выполняется в потоке планировщика.
     *
     * <p>Наружу не выпускает ничего: исключение, вылетевшее из задачи
     * {@code scheduleWithFixedDelay}, отменяет все последующие исполнения, то есть один сбой
     * заморозил бы health навсегда — и заметно это было бы только по растущему
     * {@code lastUpdateSeconds}. Пропущенный виток стоит куда дешевле остановленного цикла, поэтому
     * непредвиденное исключение логируется и виток просто заканчивается.
     */
    private void refresh() {
        try {
            refreshOnce();
        } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - scheduled task must survive Error (#141)
            log.error("{} health refresh cycle failed unexpectedly; the next cycle will run as usual",
                    storageName(), e);
        }
    }

    /**
     * Делит общий бюджет цикла на попытки подключения.
     *
     * <p>До этого пер-нодовый таймаут задавался тем же {@code healthCheckTimeoutSec}, что и бюджет
     * всего цикла. При нескольких нодах перебор не помещался в бюджет по построению: одна нода,
     * упавшая по таймауту сокета, съедала его целиком, и результат всегда был {@code DOWN(timeout)}
     * вместо содержательной причины. Тесты этого не ловили, потому что несуществующее имя падает на
     * DNS мгновенно.
     *
     * <p>Само правило деления живёт в {@link HealthCheckBudget}: баз две и они не связаны
     * наследованием, а копия разошлась бы при первой же правке.
     *
     * @param attempts число нод, которые будут перебираться; значения меньше 1 трактуются как 1
     */
    protected Duration attemptBudget(int attempts) {
        return HealthCheckBudget.perAttempt(healthCheckTimeoutSec, attempts);
    }

    private void refreshOnce() {
        if (!inFlight.compareAndSet(false, true)) {
            log.debug("{} health check is still in flight, skipping this cycle", storageName());
            return;
        }

        Future<Health> probe;
        try {
            probe = worker.submit(this::probeAndRelease);
        } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - always release inFlight on submit failure
            // Реально сюда приходит только RejectedExecutionException в гонке с шатдауном.
            inFlight.set(false);
            throw e;
        }

        try {
            publish(probe.get(healthCheckTimeoutSec, TimeUnit.SECONDS));
        } catch (TimeoutException _) {
            // Задачу не отменяем: cancel(true) не выведет поток из блокирующего сокета, а inFlight
            // не даст накопить вторую такую же.
            log.warn("{} health check exceeded {}s budget", storageName(), healthCheckTimeoutSec);
            publish(Health.down()
                    .withDetail(DETAIL_ERROR, "timeout")
                    .withDetail("timeoutSec", healthCheckTimeoutSec)
                    .build());
        } catch (ExecutionException e) {
            publish(downFrom(e.getCause()));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private void publish(Health health) {
        snapshot.set(health);
        lastUpdate = Instant.now();
    }

    private Health probeAndRelease() {
        try {
            return probe();
        } finally {
            // Освобождает задача, а не планировщик: иначе зависшая проверка перестала бы блокировать
            // следующий цикл и они начали бы копиться.
            inFlight.set(false);
        }
    }

    private Health probe() {
        if (client == null) {
            try {
                client = createClient();
            } catch (Exception e) {
                log.warn("Failed to create {} client for health checks: {}", storageName(), e.getMessage());
                client = null;
                return downFrom(e);
            }
        }

        if (client == null) {
            return Health.down()
                    .withDetail(DETAIL_ERROR, "No available " + storageName() + " connection")
                    .build();
        }

        try {
            long start = System.nanoTime();
            Health result = doHealthCheck(client);
            long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            return Health.status(result.getStatus())
                    .withDetails(result.getDetails())
                    .withDetail("pingMs", pingMs)
                    .build();
        } catch (Exception e) {
            // Клиента здесь НЕ обнуляем, в отличие от неудачного создания: и пул ClickHouse, и
            // RestClient переживают недоступность бэкенда сами и восстанавливаются на следующем
            // запросе. Пересоздание на каждый неуспешный цикл означало бы новый пул каждые N секунд,
            // пока хранилище лежит.
            log.warn("{} health check failed: {}", storageName(), e.getMessage());
            return downFrom(e);
        }
    }

    private Health downFrom(Throwable e) {
        return Health.down()
                .withDetail(DETAIL_ERROR, e.getClass().getSimpleName())
                .withDetail("message", sanitizeMessage(e.getMessage()))
                .build();
    }

    /** Тестовый хук: дождаться, пока фоновый рефреш обновит снимок хотя бы один раз. */
    boolean awaitFirstRefresh(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (lastUpdate.equals(Instant.EPOCH)) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            TimeUnit.MILLISECONDS.sleep(10);
        }
        return true;
    }

    /** Тестовый хук: снимок без детали свежести. */
    Health snapshotForTest() {
        return snapshot.get();
    }

    @SuppressWarnings("java:S112") // SPI для разнородных storage backends
    protected abstract T createClient() throws Exception;

    @SuppressWarnings("java:S112") // SPI для разнородных storage backends
    protected abstract Health doHealthCheck(T client) throws Exception;

    protected abstract void closeClient(T client) throws IOException;

    protected abstract String storageName();

    /**
     * Готовит текст ошибки к публикации в {@code /actuator/health}.
     *
     * <p>Реализация вынесена в {@link HealthMessages}, общий для всех трёх баз health-индикаторов.
     * Раньше маскирование было только в {@code ClickHouseHealthIndicator} — единственном, кто
     * переопределял этот метод; ES и OpenSearch наследовали pass-through и утекали креды в health.
     *
     * <p>Метод остаётся {@code protected} и переопределяемым: на этом построены тесты, подменяющие
     * поведение санитайзера.
     */
    protected String sanitizeMessage(String message) {
        return HealthMessages.sanitize(message);
    }

    private java.util.concurrent.ThreadFactory namedDaemonFactory(String suffix) {
        String name = storageName().toLowerCase(java.util.Locale.ROOT) + suffix;
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    private void shutdownQuietly(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException _) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void closeClientSafely(T c) {
        try {
            closeClient(c);
        } catch (IOException e) {
            log.warn("Error closing {} client: {}", storageName(), e.getMessage());
        }
    }
}
