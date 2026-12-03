package com.onec.log.exporter.auth;

import com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.TestError;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static com.onec.log.exporter.spill.SpillTestSupport.assertLostWithoutSpill;
import static com.onec.log.exporter.spill.SpillTestSupport.withSpill;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * GitLab #122: попытка подключения, кончившаяся {@code Error}, не повторяется, и батч теряется, минуя спилл.
 *
 * <p>С #122 неудачная попытка подключения — неудачная попытка записи, и запись её повторяет. {@code Error} из
 * этого правила изъят: JVM сама в беде, и спилл его не принимает (ADR-0007). Тест закрепляет поведение,
 * которое было до #122: без особого случая {@code Error} повторялся бы {@code maximum-retries} раз и уходил бы в
 * спилл, завёрнутый в исключение хранилища.
 *
 * <p>Бэкенд — заглушка над {@link AbstractBulkStorage}: путь записи общий у ES и OS. Заглушка подключена заранее,
 * поэтому подключение случается посреди сессии: первый bulk-запрос падает, запись сбрасывает клиента, и
 * следующая попытка записи подключается заново.
 */
@DisplayName("ES/OS — Error при подключении не повторяется и не спиллится (#122)")
class BulkStorageConnectErrorTest {

    @TempDir
    Path tempDir;

    @Test
    @Timeout(60)
    @DisplayName("Error из фабрики подключения: одна попытка, батч потерян без спилла")
    void errorFromConnectionAttemptIsNotRetried() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new ExportMetrics(registry);
        var storage = new ErrorOnConnectBulkStorage();

        try (FallbackEventLogWriter fallback = withSpill(storage, metrics, tempDir.resolve("spill"), "bulk")) {
            Throwable cause = assertLostWithoutSpill(fallback, registry, TestDataGenerator.generateBatch(3));

            assertInstanceOf(TestError.class, cause, "запись кончилась самим Error, без обёртки хранилища");
        }
        assertEquals(1, storage.requests.get(), "bulk-запрос один — на заранее подключённом клиенте");
        assertEquals(1, storage.connectionAttempts.get(), "Error не повторяется");
    }

    /** Первый bulk-запрос падает сетевой ошибкой, каждая попытка подключения кончается {@code Error}. */
    private static final class ErrorOnConnectBulkStorage extends FakeBulkStorage {

        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicInteger connectionAttempts = new AtomicInteger();

        ErrorOnConnectBulkStorage() {
            super(settings(), NOPLogger.NOP_LOGGER);
        }

        private static AbstractStorageSettings settings() {
            AbstractStorageSettings s = new AbstractStorageSettings() {};
            s.setMaximumRetries(3);
            s.setRetryBaseDelayMs(20);
            s.setMaxRetryTimeout(Duration.ofSeconds(1));
            return s;
        }

        @Override
        protected CompletableFuture<BulkResult> executeBulk(Object connected, IndexBatch batch) {
            requests.incrementAndGet();
            return CompletableFuture.failedFuture(new IOException("connection reset"));
        }

        @Override
        protected Object connectToNodes(List<OpenSearchNode> nodes, Duration maxRetryTimeout,
                                        AtomicInteger nodeIndex, String indexName) {
            connectionAttempts.incrementAndGet();
            throw new TestError();
        }
    }
}
