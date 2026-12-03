package com.onec.log.exporter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.logstash.LogstashNode;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.logstash.LogstashStorageSettings;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import com.onec.log.testkit.TestPorts;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.helpers.NOPLogger;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * GitLab #115: хранилище строит свой circuit breaker без реестра.
 *
 * <p>Метры circuit breaker хранилища регистрирует сессия экспортёра под его метками (ADR-0011). Хранилище,
 * которое снова передаст реестр в {@code CircuitBreaker.builder}, зарегистрирует рядом серии с одной меткой
 * {@code name}, общие для всех хранилищ своего типа, — тот самый дефект #115. Circuit breaker с реестром
 * регистрирует метры в {@code build()}, поэтому хватает собрать хранилище: сессия не нужна, в сеть хранилище
 * при сборке не ходит.
 *
 * <p>По случаю на каждое место, где строится circuit breaker хранилища: {@code AbstractHttpStorage} (Loki;
 * Alloy и VictoriaLogs строят его там же), {@code AbstractBulkStorage} (Elasticsearch и OpenSearch),
 * {@code LogstashStorage}. ClickHouse без сервера не собирается: его клиент в конструкторе создаёт базу. Его
 * случай — в {@code ClickHouseStorageIntegrationTest}.
 */
@DisplayName("Хранилище строит circuit breaker без реестра (#115)")
class StorageCircuitBreakerRegistryTest {

    private static final String BREAKER_METERS = "onec.log.circuit.breaker.";

    @TempDir
    Path tempDir;

    enum Backend {
        LOKI {
            @Override
            EventLogWriter create(int port, Path dir, ExportMetrics metrics) {
                var settings = new LokiStorageSettings();
                settings.setNodes(List.of(LokiNode.builder()
                        .host("http://localhost:" + port)
                        .authenticationType(AuthenticationType.NONE)
                        .build()));
                return new LokiStorage(settings, dir.resolve("cursor.json"), NOPLogger.NOP_LOGGER, metrics);
            }
        },
        ELASTICSEARCH {
            @Override
            EventLogWriter create(int port, Path dir, ExportMetrics metrics) {
                var settings = new ElasticSearchStorageSettings();
                settings.setIndex("eventlog");
                settings.getNodes().add(new ElasticSearchNode("http://localhost:" + port, AuthenticationType.NONE,
                        null, null, null, null));
                return new ElasticSearchStorage(settings, NOPLogger.NOP_LOGGER, metrics);
            }
        },
        OPENSEARCH {
            @Override
            EventLogWriter create(int port, Path dir, ExportMetrics metrics) {
                var settings = new OpenSearchStorageSettings();
                settings.setIndex("eventlog");
                settings.getNodes().add(new OpenSearchNode("http://localhost:" + port, AuthenticationType.NONE,
                        null, null, null, null));
                return new OpenSearchStorage(settings, NOPLogger.NOP_LOGGER, metrics);
            }
        },
        LOGSTASH {
            @Override
            EventLogWriter create(int port, Path dir, ExportMetrics metrics) {
                var settings = new LogstashStorageSettings();
                settings.setNodes(List.of(LogstashNode.builder()
                        .host("localhost:" + port)
                        .build()));
                settings.setIndex("eventlog");
                settings.setSeparation("");
                return new LogstashStorage(settings, dir.resolve("cursor.json"), NOPLogger.NOP_LOGGER, metrics);
            }
        };

        /**
         * Собирает хранилище.
         *
         * @param port    порт localhost, который никто не слушает
         * @param dir     каталог для файла курсора
         * @param metrics метрики экспорта поверх реестра теста
         * @return хранилище; закрывает тест
         */
        abstract EventLogWriter create(int port, Path dir, ExportMetrics metrics);
    }

    @ParameterizedTest
    @EnumSource(Backend.class)
    @DisplayName("собранное хранилище не регистрирует метров circuit breaker")
    void storageRegistersNoBreakerMeters(Backend backend) throws Exception {
        var registry = new SimpleMeterRegistry();
        try (EventLogWriter _ = backend.create(TestPorts.closedPort(), tempDir, new ExportMetrics(registry))) {
            List<Meter.Id> breakerMeters = registry.getMeters().stream()
                    .map(Meter::getId)
                    .filter(id -> id.getName().startsWith(BREAKER_METERS))
                    .toList();

            assertEquals(List.of(), breakerMeters, () -> backend + ": метры circuit breaker хранилища "
                    + "регистрирует сессия экспортёра, а не само хранилище");
        }
    }
}
