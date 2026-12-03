package com.onec.log.exporter.logstash;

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
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.List;

import static com.onec.log.exporter.spill.SpillTestSupport.assertLostWithoutSpill;
import static com.onec.log.exporter.spill.SpillTestSupport.withSpill;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * GitLab #122: попытка подключения, кончившаяся {@code Error}, не повторяется, и батч теряется, минуя спилл.
 *
 * <p>С #122 неудачная попытка подключения — неудачная попытка записи, и запись её повторяет. {@code Error} из
 * этого правила изъят: JVM сама в беде, и спилл его не принимает (ADR-0007). Тест закрепляет поведение,
 * которое было до #122: без особого случая {@code Error} повторялся бы {@code maximum-retries} раз и уходил бы в
 * спилл, завёрнутый в {@link LogstashStorageException}.
 *
 * <p>{@code Error} бросает строка лога о попытке подключения: другой точки внутри фабрики подключения Logstash
 * у теста нет, сокет она создаёт сама.
 */
@DisplayName("LogstashStorage — Error при подключении не повторяется и не спиллится (#122)")
class LogstashConnectErrorTest {

    private static final String TRYING_TO_CONNECT = "Trying to connect to logstash (TCP) at {}:{}";

    @TempDir
    Path tempDir;

    private final Logger storageLogger = mock(Logger.class);

    @Test
    @Timeout(60)
    @DisplayName("Error из фабрики подключения: одна попытка, батч потерян без спилла")
    void errorFromConnectionAttemptIsNotRetried() throws Exception {
        doThrow(new TestError()).when(storageLogger).info(eq(TRYING_TO_CONNECT), any(), any());
        var registry = new SimpleMeterRegistry();
        var metrics = new ExportMetrics(registry);
        var settings = new LogstashStorageSettings();
        settings.setNodes(List.of(LogstashNode.builder().host("localhost:" + TestPorts.closedPort()).build()));
        settings.setIndex("eventlog");
        settings.setSeparation("");
        var storage = new LogstashStorage(settings, tempDir.resolve("cursor.json"), storageLogger, metrics);

        try (FallbackEventLogWriter fallback = withSpill(storage, metrics, tempDir.resolve("spill"), "logstash")) {
            Throwable cause = assertLostWithoutSpill(fallback, registry, TestDataGenerator.generateBatch(3));

            assertInstanceOf(TestError.class, cause, "запись кончилась самим Error, без обёртки хранилища");
        }
        verify(storageLogger, times(1)).info(eq(TRYING_TO_CONNECT), any(), any());
    }
}
