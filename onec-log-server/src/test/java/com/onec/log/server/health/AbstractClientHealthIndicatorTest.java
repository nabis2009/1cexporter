package com.onec.log.server.health;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Поведение базы health-индикаторов: бюджет, кэш и то, что зависшая проверка не врёт задним числом.
 */
@DisplayName("AbstractClientHealthIndicator")
class AbstractClientHealthIndicatorTest {

    private static final long TIMEOUT_SEC = 1;
    private static final long REFRESH_SEC = 1;
    private static final long AWAIT_MS = 15_000;

    private TestIndicator indicator;

    @AfterEach
    void tearDown() {
        if (indicator != null) {
            indicator.releaseAll();
            indicator.cleanup();
        }
    }

    @Test
    @DisplayName("до первого рефреша статус UNKNOWN, а не UP")
    void beforeFirstRefreshStatusIsUnknown() {
        indicator = new TestIndicator();

        // start() не зовём: важно, что снимок до первой проверки не выглядит здоровым. Иначе
        // liveness-проба в первые секунды получала бы UP, которого никто не проверял.
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    @DisplayName("зависшая проверка укладывается в бюджет и не блокирует health()")
    void hangingCheckIsBoundedByBudgetAndDoesNotBlockHealth() throws Exception {
        indicator = new TestIndicator();
        indicator.hangCheck();
        indicator.start();

        assertTrue(indicator.awaitFirstRefresh(AWAIT_MS), "рефреш обязан завершиться по таймауту");

        long start = System.nanoTime();
        Health health = indicator.health();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("error", "timeout");
        assertThat(elapsedMs).isLessThan(500L);
    }

    @Test
    @DisplayName("пока проверка в полёте, следующий цикл пропускается")
    void inFlightCheckSuppressesFurtherCycles() throws Exception {
        indicator = new TestIndicator();
        indicator.hangCheck();
        indicator.start();

        assertTrue(indicator.awaitFirstRefresh(AWAIT_MS));
        // Несколько интервалов рефреша при зависшей проверке: без inFlight каждый завёл бы свою
        // задачу, и они копились бы — прервать блокирующий сокет всё равно нечем.
        TimeUnit.MILLISECONDS.sleep(REFRESH_SEC * 3000);

        assertThat(indicator.checkStarts()).isEqualTo(1);
    }

    @Test
    @DisplayName("задача, завершившаяся после таймаута, не переписывает снимок своим UP")
    void lateCompletionDoesNotOverwriteTimeoutSnapshot() throws Exception {
        indicator = new TestIndicator();
        indicator.hangCheck();
        indicator.start();

        assertTrue(indicator.awaitFirstRefresh(AWAIT_MS));
        assertThat(indicator.snapshotForTest().getDetails()).containsEntry("error", "timeout");

        // Отпускаем зависшую проверку: она успешно завершается уже ПОСЛЕ того, как планировщик
        // выставил DOWN(timeout). Если бы снимок писала сама задача, health стал бы одновременно
        // свежим и здоровым — хуже исходного дефекта, где он хотя бы честно висел.
        indicator.releaseAll();
        TimeUnit.MILLISECONDS.sleep(300);

        assertThat(indicator.snapshotForTest().getStatus()).isEqualTo(Status.DOWN);
        assertThat(indicator.snapshotForTest().getDetails()).containsEntry("error", "timeout");
    }

    @Test
    @DisplayName("неудачная проверка не пересоздаёт клиента, а неудачное создание — пересоздаёт")
    void clientIsRecreatedOnlyAfterFailedCreation() throws Exception {
        indicator = new TestIndicator();
        indicator.failCheck();
        indicator.start();

        assertTrue(indicator.awaitFirstRefresh(AWAIT_MS));
        TimeUnit.MILLISECONDS.sleep(REFRESH_SEC * 2500);
        // Пересоздание пула на каждый неуспешный цикл — это новый пул каждые N секунд, пока
        // хранилище лежит; и Hikari, и RestClient переживают недоступность сами.
        assertThat(indicator.clientCreations()).isEqualTo(1);

        indicator.cleanup();
        TestIndicator failingCreate = new TestIndicator();
        failingCreate.failCreate();
        failingCreate.start();
        assertTrue(failingCreate.awaitFirstRefresh(AWAIT_MS));
        TimeUnit.MILLISECONDS.sleep(REFRESH_SEC * 2500);
        int attempts = failingCreate.clientCreations();
        failingCreate.cleanup();

        assertThat(attempts).isGreaterThan(1);
    }

    @Test
    @DisplayName("после восстановления бэкенда снимок возвращается в UP")
    void snapshotRecoversToUp() throws Exception {
        indicator = new TestIndicator();
        indicator.failCheck();
        indicator.start();

        assertTrue(indicator.awaitFirstRefresh(AWAIT_MS));
        assertThat(indicator.snapshotForTest().getStatus()).isEqualTo(Status.DOWN);

        indicator.healCheck();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MS);
        while (indicator.snapshotForTest().getStatus() != Status.UP && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        assertThat(indicator.snapshotForTest().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    @DisplayName("сообщение об ошибке маскируется до попадания в health-детали")
    void errorMessageIsMaskedInHealthDetails() throws Exception {
        // Раньше маскирование было только в ClickHouseHealthIndicator, а база отдавала сообщение
        // как есть — ES и OpenSearch наследовали pass-through и публиковали креды драйвера
        // в /actuator/health, доступном анонимно.
        indicator = new TestIndicator();
        indicator.failCheckWithMessage("connect failed: jdbc:ch://host:8123/db?User=admin;Password=s3cret");
        indicator.start();

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MS);
        while (indicator.snapshotForTest().getStatus() != Status.DOWN && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        Object message = indicator.snapshotForTest().getDetails().get("message");
        assertThat(String.valueOf(message))
                .as("пароль не должен доезжать до health-деталей")
                .doesNotContain("s3cret")
                .contains("Password=***");
    }

    @Test
    @DisplayName("непредвиденное исключение в витке не убивает цикл обновления")
    void unexpectedFailureInRefreshDoesNotKillTheCycle() throws Exception {
        indicator = new TestIndicator();
        // Первая проверка падает, и её же обработка ошибки подложно ломается: sanitizeMessage
        // вызывается дважды — сначала в потоке worker'а, потом в потоке планировщика, когда тот
        // разворачивает ExecutionException. Второй вызов и есть RuntimeException в задаче
        // scheduleWithFixedDelay: без защиты он отменяет ВСЕ последующие исполнения, снимок
        // навсегда остаётся стартовым UNKNOWN, и заметно это только по растущему lastUpdateSeconds.
        indicator.failCheckTimes(1);
        indicator.poisonSanitize(2);
        indicator.start();

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MS);
        while (indicator.snapshotForTest().getStatus() != Status.UP && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        assertThat(indicator.snapshotForTest().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    @DisplayName("Error в витке не убивает цикл обновления (#141)")
    void errorInRefreshDoesNotKillTheCycle() throws Exception {
        indicator = new TestIndicator();
        indicator.failCheckTimes(1);
        indicator.poisonSanitizeWithError(2);
        indicator.start();

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MS);
        while (indicator.snapshotForTest().getStatus() != Status.UP && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        assertThat(indicator.snapshotForTest().getStatus()).isEqualTo(Status.UP);
    }

    /** Индикатор с управляемым поведением: клиент — просто счётчик созданий. */
    private static final class TestIndicator extends AbstractClientHealthIndicator<Object> {

        private final AtomicInteger clientCreations = new AtomicInteger();
        private final AtomicInteger checkStarts = new AtomicInteger();
        private final AtomicBoolean failCreate = new AtomicBoolean();
        private final AtomicInteger failCheckRemaining = new AtomicInteger();
        private final AtomicInteger poisonSanitizeRemaining = new AtomicInteger();
        private final AtomicInteger poisonSanitizeErrorRemaining = new AtomicInteger();
        private final AtomicReference<String> failCheckMessage = new AtomicReference<>("boom");
        private volatile CountDownLatch checkGate;

        TestIndicator() {
            super(TIMEOUT_SEC, REFRESH_SEC);
        }

        void hangCheck() {
            checkGate = new CountDownLatch(1);
        }

        void failCheck() {
            failCheckRemaining.set(Integer.MAX_VALUE);
        }

        void failCheckWithMessage(String message) {
            failCheckMessage.set(message);
            failCheckRemaining.set(Integer.MAX_VALUE);
        }

        void failCheckTimes(int times) {
            failCheckRemaining.set(times);
        }

        void healCheck() {
            failCheckRemaining.set(0);
        }

        /** Ломает sanitizeMessage на первые {@code times} вызовов. */
        void poisonSanitize(int times) {
            poisonSanitizeRemaining.set(times);
        }

        /** Ломает sanitizeMessage через Error на первые {@code times} вызовов (#141). */
        void poisonSanitizeWithError(int times) {
            poisonSanitizeErrorRemaining.set(times);
        }

        void failCreate() {
            failCreate.set(true);
        }

        void releaseAll() {
            CountDownLatch gate = checkGate;
            if (gate != null) {
                gate.countDown();
            }
        }

        int clientCreations() {
            return clientCreations.get();
        }

        int checkStarts() {
            return checkStarts.get();
        }

        @Override
        protected Object createClient() {
            clientCreations.incrementAndGet();
            if (failCreate.get()) {
                throw new IllegalStateException("cannot connect");
            }
            return new Object();
        }

        @Override
        protected Health doHealthCheck(Object client) throws InterruptedException {
            checkStarts.incrementAndGet();
            CountDownLatch gate = checkGate;
            if (gate != null) {
                gate.await();
            }
            if (failCheckRemaining.getAndUpdate(remaining -> remaining > 0 ? remaining - 1 : 0) > 0) {
                throw new IllegalStateException(failCheckMessage.get());
            }
            return Health.up().build();
        }

        @Override
        protected void closeClient(Object client) {
            // нечего закрывать
        }

        @Override
        protected String storageName() {
            return "TestStorage";
        }

        @Override
        protected String sanitizeMessage(String message) {
            if (poisonSanitizeErrorRemaining.getAndUpdate(remaining -> remaining > 0 ? remaining - 1 : 0) > 0) {
                throw new AssertionError("sanitize threw Error");
            }
            if (poisonSanitizeRemaining.getAndUpdate(remaining -> remaining > 0 ? remaining - 1 : 0) > 0) {
                throw new IllegalStateException("sanitize blew up");
            }
            return super.sanitizeMessage(message);
        }
    }
}
