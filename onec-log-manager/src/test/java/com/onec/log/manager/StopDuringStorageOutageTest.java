package com.onec.log.manager;

import ch.qos.logback.classic.Level;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchClientFactory;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.TestPorts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab #114, критерий 4: остановка менеджера во время сбоя Elasticsearch не уходит в forced shutdown
 * из-за закрытия хранилища.
 *
 * <p>ES подключается на чтении курсора. На недоступном узле сессия через {@code reading-timeout}
 * сдаётся и закрывает хранилище, а закрытие прежде ждало весь цикл подключения (~150 с) — до конца
 * своего бюджета {@code graceful + force}. Остановка менеджера ждёт потоки сессий только
 * {@code graceful}, поэтому упиралась в него и уходила в {@code shutdownNow()}. Хранилище здесь
 * настоящее, узел — закрытый порт: красный на прежнем {@code ConnectionManager} без единой заглушки.
 *
 * <p>С #122 подключение — одна попытка, и на закрытом порту чтение курсора отказывает сразу, не дожидаясь
 * {@code reading-timeout}. Тест держит прежнее обещание и при таком отказе: остановка без forced shutdown.
 */
class StopDuringStorageOutageTest {

    private static final int GRACEFUL_SEC = 3;

    @TempDir
    Path tempDir;

    @Test
    @Timeout(60)
    void stopDuringElasticsearchOutage_completesWithoutForcedShutdown() throws Exception {
        Configuration configuration = new Configuration();
        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.emptyList());
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");
        configuration.setRestartDelaySec(1);
        configuration.setReadingTimeout(1);
        configuration.setShutdownGracefulTimeoutSec(GRACEFUL_SEC);
        configuration.setShutdownForceTimeoutSec(1);

        String host = "http://localhost:" + TestPorts.closedPort();
        StorageFactory factory = _ -> {
            var settings = new ElasticSearchStorageSettings();
            settings.setIndex("stop-during-outage");
            settings.getNodes().add(new ElasticSearchNode(host, AuthenticationType.NONE, null, null, null, null));
            return new ElasticSearchStorage(settings, NOPLogger.NOP_LOGGER);
        };

        try (CapturedLog factoryLog = CapturedLog.of(ElasticSearchClientFactory.class);
             CapturedLog managerLog = CapturedLog.of(ExportersManager.class);
             ExportersManager manager = new ExportersManager(configuration, factory)) {
            manager.setMetrics(new ManagerMetrics(new SimpleMeterRegistry(), manager));
            manager.start();
            assertTrue(manager.addDirectExporter(infoBase("ib"), "DB1", "S1"));

            // Сессия читает курсор: первая попытка подключения к закрытому порту отказала, цикл
            // подключения спит до следующей.
            await().atMost(10, TimeUnit.SECONDS).until(() -> !factoryLog.events(Level.WARN).isEmpty());

            long started = System.nanoTime();
            manager.stop();
            Duration took = Duration.ofNanos(System.nanoTime() - started);

            assertTrue(managerLog.events().stream()
                            .noneMatch(e -> e.getFormattedMessage().contains("Graceful shutdown timeout")),
                    "остановка не уходит в forced shutdown: " + took);
            assertTrue(took.compareTo(Duration.ofSeconds(GRACEFUL_SEC)) < 0,
                    "сессии завершились в пределах graceful-таймаута, а не после него: " + took);
        }
    }

    /** Инфобаза прямой регистрации: без {@code 1Cv8.lgf} экспортёр не стартует. */
    private String infoBase(String name) throws IOException {
        Path logFolder = tempDir.resolve(name).resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));
        return tempDir.resolve(name).toString();
    }
}
