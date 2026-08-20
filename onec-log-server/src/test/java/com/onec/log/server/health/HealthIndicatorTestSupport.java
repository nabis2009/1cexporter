package com.onec.log.server.health;

import org.springframework.boot.health.contributor.Health;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Обвязка для тестов индикаторов с фоновым обновлением.
 *
 * <p>Проверка больше не выполняется внутри {@code health()}: он отдаёт последний снимок, а считает
 * его фоновый поток. Поэтому тесту нужно запустить обновление и дождаться первого результата — до
 * него статус честно {@code UNKNOWN}.
 */
final class HealthIndicatorTestSupport {

    private static final long AWAIT_TIMEOUT_MS = 20_000;

    private HealthIndicatorTestSupport() {
    }

    /**
     * Однократная проверка: запускает фоновое обновление, дожидается первого результата, гасит
     * индикатор и возвращает снимок.
     *
     * <p>Раньше индикатор оставался запущенным, а в javadoc стояло «для однократной проверки утечки
     * нет — планировщик демонский». Демонский поток и правда не мешает JVM завершиться, но до её
     * завершения он продолжает опрашивать бэкенд. В интеграционных тестах бэкенд — контейнер,
     * который Testcontainers гасит сразу после класса, поэтому лог прогона до самого конца засыпало
     * стек-трейсами {@code com.clickhouse…Client: Retrying.} — ровными пачками каждые
     * {@code refreshIntervalSec} по уже мёртвому порту. Тест, которому нужен живой индикатор, берёт
     * {@link #startedHealth(AbstractClientHealthIndicator)} и гасит его сам.
     *
     * <p>Снимок остаётся читаемым и после {@code cleanup()} — {@code health()} к бэкенду не ходит,
     * поэтому возвращаемое значение от остановки не страдает.
     */
    static Health refreshedHealth(AbstractClientHealthIndicator<?> indicator) {
        try {
            return startedHealth(indicator);
        } finally {
            indicator.cleanup();
        }
    }

    /**
     * То же самое, но индикатор остаётся запущенным — для тестов, которые сами проверяют поведение
     * {@code cleanup()} и потому обязаны застать его живым.
     */
    static Health startedHealth(AbstractClientHealthIndicator<?> indicator) {
        indicator.start();
        try {
            assertTrue(indicator.awaitFirstRefresh(AWAIT_TIMEOUT_MS),
                    "фоновый рефреш не обновил снимок за " + AWAIT_TIMEOUT_MS + " мс");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("ожидание первого рефреша прервано", e);
        }
        return indicator.health();
    }
}
