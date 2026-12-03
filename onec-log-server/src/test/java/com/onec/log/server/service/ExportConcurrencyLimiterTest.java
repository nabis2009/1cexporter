package com.onec.log.server.service;

import com.onec.log.starter.OnecLogProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Проверяет то, ради чего лимитер существует: число выгрузок, одновременно занимающих поток
 * Tomcat, не превышает заданного, а слот всегда возвращается — иначе после первой же ошибки
 * пропускная способность эндпоинта падала бы до нуля навсегда.
 */
class ExportConcurrencyLimiterTest {

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

    private ExportConcurrencyLimiter limiterWithSlots(int slots) {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getQuery().setMaxConcurrentExports(slots);
        return new ExportConcurrencyLimiter(properties, meterRegistry);
    }

    private double rejectedCount() {
        return meterRegistry.get("onec.log.query.export.rejected").counter().count();
    }

    private double inFlightGauge() {
        return meterRegistry.get("onec.log.query.export.inflight").gauge().value();
    }

    @Test
    void rejectsExportWhenEverySlotIsBusy() throws Exception {
        ExportConcurrencyLimiter limiter = limiterWithSlots(1);
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Thread holder = new Thread(() -> limiter.run(() -> {
            inFlight.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        holder.start();
        try {
            assertThat(inFlight.await(5, TimeUnit.SECONDS))
                    .as("первая выгрузка должна была занять единственный слот")
                    .isTrue();

            assertThat(inFlightGauge())
                    .as("занятый слот должен быть виден оператору в метрике, а не только в логе")
                    .isEqualTo(1.0);

            assertThatThrownBy(() -> limiter.run(() -> { }))
                    .isInstanceOf(ExportCapacityExceededException.class);

            // Отказ считается, а не пишется в лог: под нагрузкой, от которой лимит и защищает,
            // строка на каждый отбитый запрос сама стала бы потоком без границ.
            assertThat(rejectedCount())
                    .as("отбитая выгрузка обязана попасть в onec.log.query.export.rejected")
                    .isEqualTo(1.0);
        } finally {
            release.countDown();
            holder.join(5_000);
        }
        assertThat(inFlightGauge())
                .as("завершённая выгрузка не должна оставаться в метрике")
                .isZero();
    }

    /**
     * Слот, потерянный на ошибке, стоит дороже самой ошибки: пропускная способность эндпоинта
     * падала бы на единицу после каждого отказа хранилища и не восстанавливалась до перезапуска.
     */
    @Test
    void releasesSlotWhenExportBodyThrows() {
        ExportConcurrencyLimiter limiter = limiterWithSlots(1);

        assertThatThrownBy(() -> limiter.run(() -> {
            throw new IOException("backend died mid-export");
        }))
                .as("проверяемое исключение тела должно доходить до вызывающего как есть")
                .isInstanceOf(IOException.class)
                .hasMessage("backend died mid-export");

        AtomicInteger ran = new AtomicInteger();
        limiter.run(ran::incrementAndGet);
        assertThat(ran.get())
                .as("освободившийся слот должен снова принимать выгрузку")
                .isEqualTo(1);
    }

    /**
     * {@code 0} оставлено как явный отказ от ограничения — на случай, когда контейнер уже защищён
     * снаружи. Молча подставлять сюда лимит по умолчанию значило бы игнорировать конфигурацию.
     */
    @Test
    void runsWithoutLimitWhenConfiguredZero() throws Exception {
        ExportConcurrencyLimiter limiter = limiterWithSlots(0);
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Thread holder = new Thread(() -> limiter.run(() -> {
            inFlight.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        holder.start();
        try {
            assertThat(inFlight.await(5, TimeUnit.SECONDS)).isTrue();

            AtomicInteger ran = new AtomicInteger();
            limiter.run(ran::incrementAndGet);
            assertThat(ran.get())
                    .as("при 0 вторая одновременная выгрузка не должна отбиваться")
                    .isEqualTo(1);
        } finally {
            release.countDown();
            holder.join(5_000);
        }
    }
}
