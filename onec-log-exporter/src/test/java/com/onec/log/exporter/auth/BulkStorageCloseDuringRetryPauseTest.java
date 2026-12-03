package com.onec.log.exporter.auth;

import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.AbstractCloseDuringRetryPauseTest;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.helpers.NOPLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Закрытие во время паузы повтора записи (#123) у ES/OS. У {@link AbstractBulkStorage} две паузы повтора.
 * Bulk-запрос, который упал целиком, повторяется после сброса клиента ({@code retryWrite}). Bulk, в котором часть
 * документов отвергнута, повторяется для отвергнутых, а клиент остаётся ({@code handleBulkResponse}). Обе паузы
 * живут в общей базе ES и OS, поэтому бэкенд здесь — заглушка над ней.
 */
@ParameterizedClass
@EnumSource(BulkStorageCloseDuringRetryPauseTest.BulkFailure.class)
@DisplayName("ES/OS — закрытие во время паузы повтора записи (#123)")
class BulkStorageCloseDuringRetryPauseTest extends AbstractCloseDuringRetryPauseTest {

    @Parameter
    BulkFailure failure;

    private FailingBulkStorage storage;

    /** Как не удался bulk-запрос и, значит, какой путь повтора идёт. */
    enum BulkFailure {
        /** Запрос упал целиком: {@code retryWrite}, сброс клиента и пауза; подключается следующая попытка (#122). */
        WHOLE_REQUEST,
        /** Часть документов отвергнута: пауза и повтор только их, клиент остаётся. */
        PARTIAL
    }

    @Override
    protected FailingBulkStorage storage(ExportMetrics metrics) {
        storage = new FailingBulkStorage(failure);
        return storage;
    }

    @Override
    protected void awaitRetryPause() throws InterruptedException {
        await().atMost(10, TimeUnit.SECONDS).until(() -> storage.bulkRequests.get() >= 1);
        // До паузы клиент заглушки никто не подключает: он подключён заранее, а после неудачного bulk запись
        // только сбрасывает его. Цепочке осталось перейти к паузе.
        Thread.sleep(500);
        assertEquals(0, storage.connections.get(), "до паузы подключений нет");
    }

    @Override
    protected int sendAttempts() {
        return storage.bulkRequests.get();
    }

    /** Бэкенд, у которого каждый bulk-запрос не удаётся выбранным способом. */
    private static final class FailingBulkStorage extends FakeBulkStorage {

        private final AtomicInteger bulkRequests = new AtomicInteger();
        private final AtomicInteger connections = new AtomicInteger();
        private final BulkFailure failure;

        FailingBulkStorage(BulkFailure failure) {
            super(retryOnceAfterLongPause(new AbstractStorageSettings() {}), NOPLogger.NOP_LOGGER);
            this.failure = failure;
        }

        @Override
        protected CompletableFuture<BulkResult> executeBulk(Object connected, IndexBatch batch) {
            bulkRequests.incrementAndGet();
            return switch (failure) {
                case WHOLE_REQUEST -> CompletableFuture.failedFuture(new IllegalStateException("connection reset"));
                case PARTIAL -> {
                    List<BulkItemResult> items = new ArrayList<>();
                    for (int i = 0; i < batch.entities().size(); i++) {
                        items.add(i == 0
                                ? new BulkItemResult(String.valueOf(i), true, "mapper_parsing_exception")
                                : new BulkItemResult(String.valueOf(i), false, null));
                    }
                    yield CompletableFuture.completedFuture(new BulkResult(true, items));
                }
            };
        }

        @Override
        protected void onClientConnected() {
            connections.incrementAndGet();
        }
    }
}
