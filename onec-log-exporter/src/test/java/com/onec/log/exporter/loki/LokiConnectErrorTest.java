package com.onec.log.exporter.loki;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.TestError;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.testkit.TestDataGenerator;
import com.onec.log.testkit.TestPorts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.List;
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
 * <p>Путь подключения у HTTP-хранилищ общий ({@code AbstractHttpStorage}); Loki — его представитель.
 */
@DisplayName("LokiStorage — Error при подключении не повторяется и не спиллится (#122)")
class LokiConnectErrorTest {

    @TempDir
    Path tempDir;

    @Test
    @Timeout(60)
    @DisplayName("Error из фабрики подключения: одна попытка, батч потерян без спилла")
    void errorFromConnectionAttemptIsNotRetried() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new ExportMetrics(registry);
        var connectionAttempts = new AtomicInteger();
        var storage = new LokiStorage(settings(TestPorts.closedPort()), tempDir.resolve("cursor.json"),
                NOPLogger.NOP_LOGGER, metrics) {
            @Override
            HttpClient createHttpClient(LokiNode node) {
                connectionAttempts.incrementAndGet();
                throw new TestError();
            }
        };

        try (FallbackEventLogWriter fallback = withSpill(storage, metrics, tempDir.resolve("spill"), "loki")) {
            Throwable cause = assertLostWithoutSpill(fallback, registry, TestDataGenerator.generateBatch(3));

            assertInstanceOf(TestError.class, cause, "запись кончилась самим Error, без обёртки хранилища");
        }
        assertEquals(1, connectionAttempts.get(), "Error не повторяется");
    }

    private static LokiStorageSettings settings(int port) {
        var settings = new LokiStorageSettings();
        settings.setNodes(List.of(LokiNode.builder()
                .host("http://localhost:" + port)
                .authenticationType(AuthenticationType.NONE)
                .build()));
        return settings;
    }
}
