package com.onec.log.exporter.auth;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.exception.StorageException;
import com.onec.log.model.EventLogPosition;
import com.onec.log.exporter.connection.ConnectionManager;
import com.onec.log.exporter.elasticsearch.ElasticSearchClientFactory;
import com.onec.log.exporter.elasticsearch.ElasticSearchNode;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorageSettings;
import com.onec.log.exporter.opensearch.OpenSearchClientFactory;
import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorageSettings;
import com.onec.log.testkit.CapturedLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab #114: закрытие хранилища ES/OS, пока идёт попытка подключения, не ждёт её конца.
 *
 * <p>Сценарий из #110: ES/OS подключаются на чтении курсора в начале сессии, а сессия через 5 с
 * ({@code reading-timeout}) сдаётся и закрывает хранилище. Прежде {@code close()} ждал непрерываемую
 * блокировку, которую держит подключение, — до #122 весь цикл подключения, около 150 с.
 *
 * <p>С #122 подключение — одна попытка, один проход по узлам без пауз. Закрытый порт отказывает сразу, и
 * попытка кончается раньше, чем её застанет закрытие, — обрывать нечего. Долгой попытку делает молчащий
 * сервер: он принимает соединение и не отвечает, попытка сидит в ожидании пинга, и прерывание должно
 * достать её там.
 */
@DisplayName("ES/OS — закрытие во время попытки подключения (#114)")
class BulkStorageCloseDuringConnectTest {

    /** За это время новая попытка подключения после закрытия была бы видна в журнале фабрики. */
    private static final Duration QUIET_AFTER_CLOSE = Duration.ofMillis(3_500);

    /** Логгеры HTTP-клиентов: Apache HttpClient 5 у OpenSearch, 4 — у Elasticsearch. */
    private static final List<String> HTTP_CLIENT_LOGGERS = List.of("org.apache.hc", "org.apache.http");

    private final List<AutoCloseable> cleanup = new ArrayList<>();

    @AfterEach
    void cleanUp() throws Exception {
        for (AutoCloseable resource : cleanup.reversed()) {
            resource.close();
        }
    }

    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of(Backend.ELASTICSEARCH, Unreachable.SILENT_SERVER),
                Arguments.of(Backend.OPENSEARCH, Unreachable.SILENT_SERVER));
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("cases")
    @Timeout(90)
    @DisplayName("close() обрывает попытку подключения: возвращается сразу, новых попыток подключения нет, "
            + "чтение курсора отказывает; закрытие не добавляет WARN фабрики, HTTP-клиент не пишет ERROR")
    void closeCutsConnectionAttempt(Backend backend, Unreachable unreachable) throws Exception {
        CapturedLog factoryLog = capture(CapturedLog.of(backend.factory));
        CapturedLog managerLog = capture(CapturedLog.of(ConnectionManager.class));
        List<CapturedLog> httpClientLogs = HTTP_CLIENT_LOGGERS.stream()
                .map(CapturedLog::of)
                .map(this::capture)
                .toList();
        Endpoint endpoint = unreachable.open(cleanup);

        AbstractBulkStorage<?, ?> storage = backend.create(endpoint.host());
        cleanup.add(storage);
        CompletableFuture<EventLogPosition> cursor = storage.readEventLogPositionAsync();

        // Попытка подключения ждёт пинга: сервер принял соединение и молчит.
        await().atMost(10, TimeUnit.SECONDS).until(() -> endpoint.acceptedConnections().getAsInt() >= 1);
        long warningsBeforeClose = warnings(factoryLog);

        assertTimeoutPreemptively(Duration.ofSeconds(3), storage::close,
                "закрытие не должно ждать конца попытки подключения");

        var ex = assertThrows(ExecutionException.class, () -> cursor.get(1, TimeUnit.SECONDS));
        var failure = assertInstanceOf(StorageException.class, ex.getCause(),
                "чтение курсора отказывает закрытием хранилища, а не ждёт попытку подключения");
        assertEquals("Storage is closed", failure.getMessage());

        long infoAndAboveAtClose = infoAndAbove(factoryLog);
        Thread.sleep(QUIET_AFTER_CLOSE);
        assertEquals(infoAndAboveAtClose, infoAndAbove(factoryLog),
                "после закрытия фабрика молчит: попыток подключения больше нет");
        assertTrue(managerLog.events(Level.WARN).isEmpty(),
                "попытка остановилась сама, без истечения предела ожидания: " + managerLog.events());
        assertEquals(warningsBeforeClose, warnings(factoryLog),
                "попытка подключения, оборванная закрытием, не пишется в WARN: " + factoryLog.events());
        List<ILoggingEvent> httpClientErrors = httpClientLogs.stream()
                .flatMap(log -> log.events(Level.ERROR).stream())
                .toList();
        assertTrue(httpClientErrors.isEmpty(),
                "HTTP-клиент не пишет ERROR, когда закрытие обрывает попытку подключения: " + httpClientErrors);
    }

    /**
     * Записи фабрики на INFO и выше: их пишет каждая попытка подключения. DEBUG не считается: его пишет и
     * поток IO-реактора OpenSearch, который останавливается уже после закрытия.
     */
    private static long infoAndAbove(CapturedLog factoryLog) {
        return factoryLog.events().stream()
                .filter(e -> e.getLevel().isGreaterOrEqual(Level.INFO))
                .count();
    }

    private static long warnings(CapturedLog factoryLog) {
        return factoryLog.events(Level.WARN).size();
    }

    private CapturedLog capture(CapturedLog log) {
        cleanup.add(log);
        return log;
    }

    enum Backend {
        ELASTICSEARCH(ElasticSearchClientFactory.class) {
            @Override
            AbstractBulkStorage<?, ?> create(String host) {
                var settings = new ElasticSearchStorageSettings();
                settings.setIndex("close-during-connect");
                settings.getNodes().add(new ElasticSearchNode(host, AuthenticationType.NONE,
                        null, null, null, null));
                return new ElasticSearchStorage(settings, NOPLogger.NOP_LOGGER);
            }
        },
        OPENSEARCH(OpenSearchClientFactory.class) {
            @Override
            AbstractBulkStorage<?, ?> create(String host) {
                var settings = new OpenSearchStorageSettings();
                settings.setIndex("close-during-connect");
                settings.getNodes().add(new OpenSearchNode(host, AuthenticationType.NONE,
                        null, null, null, null));
                return new OpenSearchStorage(settings, NOPLogger.NOP_LOGGER);
            }
        };

        /** Фабрика клиентов: её логгер пишет попытки подключения. */
        private final Class<?> factory;

        Backend(Class<?> factory) {
            this.factory = factory;
        }

        abstract AbstractBulkStorage<?, ?> create(String host);
    }

    enum Unreachable {
        SILENT_SERVER {
            @Override
            Endpoint open(List<AutoCloseable> cleanup) throws IOException {
                var server = new SilentServer();
                cleanup.add(server);
                return new Endpoint("http://localhost:" + server.port(), server::acceptedConnections);
            }
        };

        abstract Endpoint open(List<AutoCloseable> cleanup) throws IOException;
    }

    /** Недоступный узел: адрес и сколько соединений он принял. */
    record Endpoint(String host, IntSupplier acceptedConnections) {
    }

    /** Принимает соединения и держит их открытыми, ничего не отвечая. */
    private static final class SilentServer implements AutoCloseable {

        private final ServerSocket serverSocket = new ServerSocket(0);
        private final List<Socket> accepted = new CopyOnWriteArrayList<>();
        private final Thread acceptor;

        private SilentServer() throws IOException {
            acceptor = Thread.ofVirtual().start(this::acceptForever);
        }

        private void acceptForever() {
            while (!serverSocket.isClosed()) {
                try {
                    accepted.add(serverSocket.accept());
                } catch (IOException _) {
                    return;
                }
            }
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        int acceptedConnections() {
            return accepted.size();
        }

        @Override
        public void close() throws Exception {
            serverSocket.close();
            acceptor.join(1_000);
            for (Socket socket : accepted) {
                socket.close();
            }
        }
    }
}
