package com.onec.log.exporter;

import ch.qos.logback.classic.Level;
import com.onec.log.core.EventLogQueryService;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.elasticsearch.ElasticSearchClientFactory;
import com.onec.log.exporter.elasticsearch.ElasticSearchEventLogQueryService;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.opensearch.OpenSearchClientFactory;
import com.onec.log.exporter.opensearch.OpenSearchEventLogQueryService;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.TestPorts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * GitLab #122: запрос к недоступному ES/OS отказывает за одну попытку подключения.
 *
 * <p>Сервис запросов подключается так же, как хранилище: одна попытка — один проход по узлам без пауз. Повтора
 * внутри нет: следующий запрос сделает новую попытку. Прежде запрос ждал цикл подключения — 10 попыток с паузами
 * до {@code max-retry-timeout-sec}, около 150 с на закрытом порту, — и на прежнем коде тест красный по времени.
 */
@DisplayName("Сервисы запросов ES/OS — запрос к недоступному узлу отказывает за одну попытку подключения (#122)")
class QueryServiceConnectAttemptTest {

    @ParameterizedTest
    @EnumSource(Backend.class)
    @Timeout(60)
    void queryFailsAfterOneConnectionAttempt(Backend backend) throws Exception {
        String host = "http://localhost:" + TestPorts.closedPort();

        try (CapturedLog factoryLog = CapturedLog.of(backend.factory);
             AutoCloseable service = backend.create(host)) {
            var query = (EventLogQueryService) service;

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(ExecutionException.class,
                    () -> query.searchEvents(EventLogSearchCriteria.defaults()).get(10, TimeUnit.SECONDS)),
                    "запрос не ждёт цикл подключения");

            long attempts = factoryLog.events(Level.INFO).stream()
                    .filter(e -> e.getMessage().equals("{} trying to connect to {}"))
                    .count();
            assertEquals(1, attempts, "одна попытка подключения к единственному узлу");
        }
    }

    enum Backend {
        ELASTICSEARCH(ElasticSearchClientFactory.class) {
            @Override
            AutoCloseable create(String host) {
                var settings = new ElasticSearchStorageSettings();
                settings.setIndex("query");
                settings.getNodes().add(new ElasticSearchNode(host, AuthenticationType.NONE,
                        null, null, null, null));
                return new ElasticSearchEventLogQueryService(settings, null);
            }
        },
        OPENSEARCH(OpenSearchClientFactory.class) {
            @Override
            AutoCloseable create(String host) {
                var settings = new OpenSearchStorageSettings();
                settings.setIndex("query");
                settings.getNodes().add(new OpenSearchNode(host, AuthenticationType.NONE,
                        null, null, null, null));
                return new OpenSearchEventLogQueryService(settings, null);
            }
        };

        /** Фабрика клиентов: её логгер пишет попытки подключения. */
        private final Class<?> factory;

        Backend(Class<?> factory) {
            this.factory = factory;
        }

        abstract AutoCloseable create(String host);
    }
}
