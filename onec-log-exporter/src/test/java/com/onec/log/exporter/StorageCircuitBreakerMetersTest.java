package com.onec.log.exporter;

import ch.qos.logback.classic.Level;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOwner;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillTestSupport;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.CapturedLog;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GitLab #115: метры circuit breaker хранилища — на экспортёр, а не на тип бэкенда.
 *
 * <p>Имя circuit breaker хранилища — тип бэкенда ({@code loki-storage}), поэтому метры с одной меткой
 * {@code name} делили все хранилища одного типа: гейдж читал первое из них, а закрытие любого снимало серии у
 * всех. Метры регистрирует сессия экспортёра под его метками {@code destination}, {@code exporter},
 * {@code qualifier} (ADR-0011).
 *
 * <p>Тесты идут через настоящие {@link EventLogExporter} и {@link LokiStorage}: связь «сессия → circuit breaker
 * её хранилища» — часть того, что проверяется. Хранилище в сеть не ходит: состояние circuit breaker тест
 * задаёт вызовами через сам circuit breaker. Порог — одна неудача, ожидание в OPEN — минута, чтобы OPEN не
 * кончился посреди теста.
 */
@DisplayName("Метры circuit breaker хранилища — на экспортёр, а не на тип бэкенда (#115)")
class StorageCircuitBreakerMetersTest {

    private static final String STATE = "onec.log.circuit.breaker.state";
    private static final String CALLS = "onec.log.circuit.breaker.calls";

    @TempDir
    Path tempDir;

    private final AtomicInteger storages = new AtomicInteger();
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;
    private EventLogExporterSettings settings;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
        settings = mock(EventLogExporterSettings.class);
        when(settings.getLogFolder()).thenReturn(tempDir.toString());
        when(settings.getPortion()).thenReturn(10);
        when(settings.getWritingMaxDop()).thenReturn(1);
        when(settings.getCollectedFactor()).thenReturn(2);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(5);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
    }

    @Test
    @DisplayName("два экспортёра в один бэкенд — у каждого своя серия состояния, серий без экспортёра нет")
    void eachExporterOfOneBackendHasItsOwnState() throws Exception {
        LokiStorage first = storage();
        LokiStorage second = storage();
        try (var _ = session(first, "db-a", "qa"); var _ = session(second, "db-b", "qb")) {
            open(first);

            assertEquals(1.0, state("db-a", "qa"), "circuit breaker первого экспортёра разомкнут");
            assertEquals(0.0, state("db-b", "qb"), "у второго свой circuit breaker, и он замкнут");
            List<Gauge> gauges = List.copyOf(registry.find(STATE).tag("name", "loki-storage").gauges());
            assertEquals(2, gauges.size(), "по серии на экспортёр");
            assertTrue(gauges.stream().allMatch(g -> g.getId().getTag("exporter") != null),
                    "серия только с name общая для всех хранилищ типа: " + gauges);
        }
    }

    @Test
    @DisplayName("закрытие сессии одного экспортёра не снимает метры другого")
    void closingOneSessionKeepsTheOthersMeters() throws Exception {
        LokiStorage first = storage();
        LokiStorage second = storage();
        try (var _ = session(second, "db-b", "qb")) {
            session(first, "db-a", "qa").close();

            open(second);

            assertEquals(1.0, state("db-b", "qb"), "гейдж второго жив и читает его circuit breaker");
            assertEquals(1.0, calls("db-b", "qb", "failure"), "неудача второго учтена в его счётчике");
        }
    }

    @Test
    @DisplayName("сессии одного экспортёра перекрываются — серия у новой, закрытие старой её не трогает")
    void newestSessionOfOneExporterHoldsTheSeries() throws Exception {
        LokiStorage previous = storage();
        LokiStorage current = storage();
        EventLogExporter previousSession = session(previous, "db", "q");
        try (var _ = session(current, "db", "q")) {
            open(current);
            assertEquals(1.0, state("db", "q"), "гейдж читает circuit breaker новой сессии");

            previousSession.close();

            assertEquals(1.0, state("db", "q"), "закрытие прежней сессии не отвязало новую");
            reject(current);
            assertEquals(1.0, calls("db", "q", "rejected"), "счётчики новой сессии остались в реестре");
        } finally {
            previousSession.close();
        }
    }

    @Test
    @DisplayName("между сессиями гейдж — NaN, счётчики живут через перезапуск сессии")
    void gaugeIsNaNBetweenSessionsAndCountersRunOn() throws Exception {
        LokiStorage first = storage();
        try (var _ = session(first, "db", "q")) {
            open(first);
            reject(first);
        }

        assertTrue(Double.isNaN(state("db", "q")), "сессии нет — состояния нет");
        assertEquals(1.0, calls("db", "q", "rejected"), "счётчик пережил конец сессии");

        LokiStorage second = storage();
        try (var _ = session(second, "db", "q")) {
            assertEquals(0.0, state("db", "q"), "новая сессия — новый circuit breaker, замкнутый");
            open(second);
            reject(second);
            assertEquals(2.0, calls("db", "q", "rejected"), "счётчик монотонен через сессии");
        }
    }

    @Test
    @DisplayName("снятие экспортёра снимает метры его circuit breaker")
    void unregisterExporterRemovesBreakerMeters() throws Exception {
        try (var _ = session(storage(), "db", "q"); var _ = session(storage(), "db-other", "qo")) {
            metrics.unregisterExporter("db", "q");

            assertTrue(registry.find(STATE).tag("exporter", "db").gauges().isEmpty(), "метры сняты");
            assertNotNull(registry.find(STATE).tag("exporter", "db-other").gauge(), "соседа не тронули");
        }
    }

    @Test
    @DisplayName("за капом экспортёр — _overflow со своим qualifier, серии не делятся")
    void exporterPastTheCapKeepsItsOwnSeries() throws Exception {
        metrics = new ExportMetrics(registry, 1);
        LokiStorage first = storage();
        LokiStorage second = storage();
        try (var _ = session(first, "db-a", "qa"); var _ = session(second, "db-b", "qb")) {
            open(second);

            assertEquals(0.0, state("db-a", "qa"));
            assertEquals(1.0, state("_overflow", "qb"), "второй за капом, но со своей серией");
        }
    }

    @Test
    @DisplayName("без ExportContext — _unknown/_none")
    void sessionWithoutContextIsUnknown() throws Exception {
        LokiStorage storage = storage();
        try (var _ = new EventLogExporter(settings, storage, storage, mock(EventLogReaderFactory.class),
                mock(Logger.class), metrics, null)) {
            open(storage);

            assertEquals(1.0, state("_unknown", "_none"));
        }
    }

    @Test
    @DisplayName("за декоратором спилла сессия находит circuit breaker хранилища")
    void sessionFindsTheBreakerBehindTheSpillDecorator() throws Exception {
        LokiStorage storage = storage();
        FallbackEventLogWriter fallback =
                SpillTestSupport.withSpill(storage, metrics, tempDir.resolve("spill"), "loki");
        try (var _ = new EventLogExporter(settings, fallback, fallback, mock(EventLogReaderFactory.class),
                mock(Logger.class), metrics, context("db", "q"))) {
            open(storage);

            assertEquals(1.0, state("db", "q"));
        }
    }

    /**
     * Сессия отпускает привязку после закрытия writer'а: декоратор спилла при закрытии ещё проигрывает буфер и
     * дренирует записи в полёте через circuit breaker хранилища, и эти вызовы — того же экспортёра.
     */
    @Test
    @DisplayName("вызов, который writer делает при закрытии сессии, учтён в метрах экспортёра")
    void callTheWriterMakesWhileClosingIsCounted() throws Exception {
        new EventLogExporter(settings, new ClosingWriter(), mock(EventLogPositionReader.class),
                mock(EventLogReaderFactory.class), mock(Logger.class), metrics, context("db", "q")).close();

        assertEquals(1.0, calls("db", "q", "failure"), "неудача при закрытии writer'а учтена");
    }

    /**
     * Micrometer пишет о повторной регистрации гейджа через {@code WarnThenDebugLogger}: WARN один раз на JVM,
     * дальше DEBUG. Поэтому захват — на уровне DEBUG и по тексту, а не по уровню.
     */
    @Test
    @DisplayName("Micrometer не пишет о повторной регистрации гейджа — ни при двух экспортёрах, ни при новой сессии")
    void noDuplicateGaugeRegistration() throws Exception {
        var micrometer = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("io.micrometer");
        Level saved = micrometer.getLevel();
        micrometer.setLevel(Level.DEBUG);
        try (CapturedLog log = CapturedLog.of("io.micrometer")) {
            try (var _ = session(storage(), "db-a", "qa"); var _ = session(storage(), "db-b", "qb")) {
                session(storage(), "db-a", "qa").close();
            }

            assertFalse(log.events().stream()
                            .anyMatch(e -> e.getFormattedMessage().contains("has been already registered")),
                    () -> "повторная регистрация метра: " + log.events());
        } finally {
            micrometer.setLevel(saved);
        }
    }

    // --- helpers -------------------------------------------------------------------------------------

    /** Writer со своим circuit breaker, который при закрытии делает через него вызов — неудачный. */
    private static final class ClosingWriter implements EventLogWriter, CircuitBreakerOwner {
        private final CircuitBreaker breaker = CircuitBreaker.builder("closing-storage").build();

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CircuitBreaker getCircuitBreaker() {
            return breaker;
        }

        @Override
        public void close() throws Exception {
            try {
                breaker.execute(() -> {
                    throw new IOException("хранилище недоступно при закрытии");
                });
            } catch (IOException _) {
                // учтённая неудача — то, что проверяет тест
            }
        }
    }

    private LokiStorage storage() {
        var node = LokiNode.builder()
                .host("http://localhost:1")
                .authenticationType(AuthenticationType.NONE)
                .build();
        var lokiSettings = new LokiStorageSettings();
        lokiSettings.setNodes(List.of(node));
        lokiSettings.setCircuitBreakerFailureThreshold(1);
        lokiSettings.setCircuitBreakerWaitDurationSec(60);
        return new LokiStorage(lokiSettings, tempDir.resolve("cursor-" + storages.incrementAndGet() + ".json"),
                mock(Logger.class), metrics);
    }

    private EventLogExporter session(LokiStorage storage, String db, String qualifier) {
        return new EventLogExporter(settings, storage, storage, mock(EventLogReaderFactory.class),
                mock(Logger.class), metrics, context(db, qualifier));
    }

    private static ExportContext context(String db, String qualifier) {
        return new ExportContext("exporter-" + db, db, null, StorageType.LOKI, qualifier);
    }

    /** Размыкает circuit breaker хранилища одной учтённой неудачей. */
    private static void open(LokiStorage storage) {
        CircuitBreaker breaker = storage.getCircuitBreaker();
        assertThrows(IOException.class, () -> breaker.execute(() -> {
            throw new IOException("Loki недоступен");
        }));
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
    }

    /** Вызов, который разомкнутый circuit breaker отвергает. */
    private static void reject(LokiStorage storage) {
        assertThrows(CircuitBreakerOpenException.class, () -> storage.getCircuitBreaker().execute(() -> null));
    }

    private double state(String exporter, String qualifier) {
        Gauge gauge = registry.find(STATE).tag("exporter", exporter).tag("qualifier", qualifier).gauge();
        assertNotNull(gauge, () -> "нет серии состояния для " + exporter + "/" + qualifier + ": "
                + registry.find(STATE).gauges().stream().map(Gauge::getId).toList());
        return gauge.value();
    }

    private double calls(String exporter, String qualifier, String outcome) {
        Counter counter = registry.find(CALLS)
                .tag("exporter", exporter).tag("qualifier", qualifier).tag("outcome", outcome).counter();
        assertNotNull(counter, () -> "нет счётчика " + outcome + " для " + exporter + "/" + qualifier);
        return counter.count();
    }
}
