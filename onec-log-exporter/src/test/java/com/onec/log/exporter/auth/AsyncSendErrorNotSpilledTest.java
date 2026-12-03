package com.onec.log.exporter.auth;

import com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.TestError;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static com.onec.log.exporter.spill.SpillTestSupport.assertLostWithoutSpill;
import static com.onec.log.exporter.spill.SpillTestSupport.withSpill;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;

/**
 * GitLab #129: {@link Error} из асинхронной отправки HTTP-хранилищ и ES/OS не повторяется и не
 * заворачивается в исключение хранилища, поэтому декоратор спилла не спиллит батч (ADR-0007).
 */
@DisplayName("HTTP и ES/OS — Error из асинхронной отправки не повторяется и не спиллится (#129)")
class AsyncSendErrorNotSpilledTest {

    @TempDir
    Path tempDir;

    @Test
    @Timeout(30)
    @DisplayName("ES/OS: Error из failed future executeBulk не повторяется и не спиллится")
    void bulkStoragePassesAsyncSendErrorThroughWithoutRetryOrSpill() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new ExportMetrics(registry);
        var storage = new ErrorOnSendBulkStorage();

        try (FallbackEventLogWriter fallback = withSpill(storage, metrics, tempDir.resolve("bulk-spill"), "bulk")) {
            Throwable cause = assertLostWithoutSpill(fallback, registry, TestDataGenerator.generateBatch(3));
            assertInstanceOf(TestError.class, cause, "запись должна завершиться самим Error, без обёртки хранилища");
            assertEquals(1, storage.sendAttempts.get(), "Error из executeBulk не должен повторяться");
            assertEquals(0, storage.resets.get(), "на Error клиент не сбрасывается до закрытия хранилища");
        }
    }

    @Test
    @Timeout(30)
    @DisplayName("HTTP: Error из failed future отправки не повторяется и не спиллится")
    void httpStoragePassesAsyncSendErrorThroughWithoutRetryOrSpill() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new ExportMetrics(registry);
        var cursorStorage = new LogstashCursorStorage(
                tempDir.resolve("cursor.json"), NOPLogger.NOP_LOGGER, null, 1, 10, 60);
        var storage = new ErrorOnSendHttpStorage(cursorStorage);

        try (FallbackEventLogWriter fallback = withSpill(storage, metrics, tempDir.resolve("http-spill"), "http")) {
            Throwable cause = assertLostWithoutSpill(fallback, registry, TestDataGenerator.generateBatch(3));
            assertInstanceOf(TestError.class, cause, "запись должна завершиться самим Error, без обёртки хранилища");
        }
        assertEquals(1, storage.sendAttempts.get(), "Error из sendAsync не должен повторяться");
    }

    private static AbstractStorageSettings retrySettings() {
        AbstractStorageSettings s = new AbstractStorageSettings() {};
        s.setMaximumRetries(3);
        s.setRetryBaseDelayMs(20);
        s.setMaxRetryTimeout(Duration.ofSeconds(1));
        return s;
    }

    private static final class ErrorOnSendBulkStorage extends FakeBulkStorage {

        private final AtomicInteger sendAttempts = new AtomicInteger();
        private final AtomicInteger resets = new AtomicInteger();

        ErrorOnSendBulkStorage() {
            super(retrySettings(), NOPLogger.NOP_LOGGER);
        }

        @Override
        protected CompletableFuture<BulkResult> executeBulk(Object connected, IndexBatch batch) {
            sendAttempts.incrementAndGet();
            return CompletableFuture.failedFuture(new TestError());
        }

        @Override
        protected void closeConnectedClient(Object client) {
            resets.incrementAndGet();
        }
    }

    private static final class FakeNode extends AbstractStorageNode {
        FakeNode() {
            setHost("http://localhost:3100");
            setAuthenticationType(AuthenticationType.NONE);
        }
    }

    private static final class ErrorOnSendHttpStorage extends AbstractHttpStorage<FakeNode, HttpClient> {

        private final AtomicInteger sendAttempts = new AtomicInteger();

        ErrorOnSendHttpStorage(LogstashCursorStorage cursorStorage) {
            super(retrySettings(), List.of(new FakeNode()),
                    new TestConnectionParams<>(cursorStorage, mock(HttpClient.class), new FakeNode()),
                    NOPLogger.NOP_LOGGER, null, Duration.ofSeconds(5));
        }

        @Override
        protected CompletableFuture<Void> doSendAsync(List<EventLogItem> entities, int attempt) {
            sendAttempts.incrementAndGet();
            HttpClient client = connectionManager.getClient();
            return handleResponseWithMdc(
                    CompletableFuture.<String>failedFuture(new TestError()),
                    (_, ex) -> retryWithStrategy(entities, attempt, ex, client));
        }

        @Override protected String getStorageType() { return "fake-http"; }
        @Override protected String getHealthCheckPath() { return "/ready"; }
        @Override protected boolean isSuccessfulStatusCode(int statusCode) { return statusCode == 200; }
        @Override protected HttpClient newHttpClientForNode(FakeNode node) { return mock(HttpClient.class); }
        @Override protected HttpClient createConnection(HttpClient client, FakeNode node) { return client; }
        @Override protected HttpClient getHttpClient(HttpClient connection) { return connection; }
        @Override protected Duration getConnectTimeout(FakeNode node) { return Duration.ofSeconds(1); }
        @Override protected RuntimeException createStorageException(String message) { return new RuntimeException(message); }
        @Override protected RuntimeException createStorageException(String message, Throwable cause) { return new RuntimeException(message, cause); }
    }
}
