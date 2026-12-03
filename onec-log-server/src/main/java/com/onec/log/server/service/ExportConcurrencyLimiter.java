package com.onec.log.server.service;

import com.onec.log.starter.OnecLogProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Держит число одновременных выгрузок в заданных границах, защищая пул потоков Tomcat.
 *
 * <p>Выгрузка ({@code GET /api/events/export}) пишет ответ синхронно и занимает поток на всё время
 * обхода выборки. Лимитер — единственное место, где это время превращается в ограниченный ресурс:
 * сверх лимита запрос отбивается, а не встаёт в очередь.
 *
 * <p><b>Ожидания слота нет намеренно.</b> Поток, припаркованный на {@code acquire()}, — это тот
 * самый поток Tomcat, ради которого всё и затевалось: очередь ожидающих исчерпала бы пул ровно так
 * же, как очередь работающих, только незаметнее. Поэтому {@link Semaphore#tryAcquire()} без
 * таймаута: либо слот свободен сейчас, либо клиент получает отказ и повторяет запрос.
 *
 * <p>Протокол «занять → освободить» заперт внутри {@link #run}: вызывающий передаёт тело выгрузки
 * и не может забыть вернуть слот ни на успешном пути, ни на исключении.
 *
 * <p><b>Отказ считается метрикой, а не пишется в лог по каждому случаю.</b> Отбитый запрос дёшев
 * ровно настолько, насколько его дёшево повторить, — WARN на каждый отказ превращал бы защиту от
 * исчерпания пула в источник неограниченного потока строк в лог, то есть менял бы один вектор
 * отказа на другой. Сигнал живёт в {@code onec.log.query.export.rejected}.
 */
@Component
public class ExportConcurrencyLimiter {

    private static final Logger log = LoggerFactory.getLogger(ExportConcurrencyLimiter.class);

    /**
     * {@code max-concurrent-exports = 0} («без ограничения») выражается семафором на
     * {@link Integer#MAX_VALUE} разрешений, а не отдельной веткой: отсутствие лимита — это
     * лимит, до которого не дойти, и отдельный код для него пришлось бы проверять отдельным
     * тестом, ничего не проверяя по существу.
     */
    private final Semaphore slots;
    private final int maxConcurrentExports;
    private final AtomicInteger exportsInFlight = new AtomicInteger();
    private final Counter rejectedCounter;

    public ExportConcurrencyLimiter(OnecLogProperties properties, MeterRegistry meterRegistry) {
        this.maxConcurrentExports = Objects.requireNonNull(properties).getQuery().getMaxConcurrentExports();
        this.slots = new Semaphore(maxConcurrentExports > 0 ? maxConcurrentExports : Integer.MAX_VALUE);

        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.rejectedCounter = Counter.builder("onec.log.query.export.rejected")
                .description("Exports refused because every concurrent export slot was busy")
                .register(meterRegistry);
        Gauge.builder("onec.log.query.export.inflight", exportsInFlight, AtomicInteger::doubleValue)
                .description("Exports currently holding a servlet container thread")
                .register(meterRegistry);

        if (maxConcurrentExports <= 0) {
            log.warn("Export concurrency is unlimited (onec.log.query.max-concurrent-exports=0): "
                    + "concurrent exports can exhaust the servlet container thread pool");
        }
    }

    /**
     * Выполняет тело выгрузки, заняв слот на всё её время.
     *
     * @param action тело выгрузки; его проверяемое исключение пробрасывается как есть
     * @throws ExportCapacityExceededException если свободных слотов нет — тело не запускается
     */
    public <E extends Exception> void run(ExportAction<E> action) throws E {
        Objects.requireNonNull(action, "action must not be null");

        if (!slots.tryAcquire()) {
            rejectedCounter.increment();
            log.debug("Export rejected: all {} concurrent export slot(s) are busy", maxConcurrentExports);
            throw new ExportCapacityExceededException(
                    "All " + maxConcurrentExports + " concurrent export slot(s) are busy");
        }
        exportsInFlight.incrementAndGet();
        try {
            action.run();
        } finally {
            exportsInFlight.decrementAndGet();
            slots.release();
        }
    }

    /** Тело выгрузки; выделено в тип, чтобы {@link #run} мог пропускать проверяемое исключение. */
    @FunctionalInterface
    public interface ExportAction<E extends Exception> {
        void run() throws E;
    }
}
