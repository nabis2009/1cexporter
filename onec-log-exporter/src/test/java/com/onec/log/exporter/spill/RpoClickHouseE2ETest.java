package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.EventLogExporter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * RPO=0 acceptance test for the spill pipeline against a real ClickHouse backend (the JDBC family
 * representative — see {@code docs/design/spill-rpo.md} §11 and the Track A plan).
 *
 * <p>Drives the full exporter (reader → exporter → {@link FallbackEventLogWriter} → real
 * {@link ClickHouseStorage}) and asserts on the <em>durable</em> cursor row in ClickHouse'
 * {@code EventLogCursors} table — not on in-memory state — that:
 * <ul>
 *   <li>R1/R3 — while the storage write path is down, every batch spills and the durable cursor is
 *       <b>held</b> (no row, or no advance) past spilled data; once storage recovers, replay drains the
 *       spill and the cursor advances to the last position with all data in {@code EventLogItems};</li>
 *   <li>R1 + restart — if spill files are <b>lost</b> before replay, the held cursor means a restart
 *       re-reads the lost events from source and nothing is permanently lost (count == source);</li>
 *   <li>R5 — with healthy storage, no spill is created and the cursor advances normally (no regression).</li>
 * </ul>
 */
@Testcontainers
class RpoClickHouseE2ETest {

    private static final Logger LOGGER = LoggerFactory.getLogger(RpoClickHouseE2ETest.class);
    private static final int CLICKHOUSE_HTTP_PORT = 8123;
    private static final int CLICKHOUSE_NATIVE_PORT = 9000;
    private static final String DB_NAME = "default";
    private static final String DB_USER = "default";
    private static final String DB_PASSWORD = "test";
    private static final String DESTINATION = "clickhouse";

    @SuppressWarnings("resource")
    @Container
    static final GenericContainer<?> clickHouseContainer = new GenericContainer<>(TestContainerImages.clickhouse())
            .withExposedPorts(CLICKHOUSE_HTTP_PORT, CLICKHOUSE_NATIVE_PORT)
            .withEnv("CLICKHOUSE_DB", DB_NAME)
            .withEnv("CLICKHOUSE_USER", DB_USER)
            .withEnv("CLICKHOUSE_PASSWORD", DB_PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .waitingFor(Wait.forHttp("/ping")
                    .forPort(CLICKHOUSE_HTTP_PORT)
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(60)));

    @TempDir
    Path tempDir;

    private String jdbcUrl;
    private Path spillDir;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;
    private EventLogExporterSettings settings;
    private EventLogPositionReader positionReader;
    private EventLogReaderFactory readerFactory;
    private Logger logger;

    @BeforeEach
    void setUp() throws IOException {
        assertTrue(clickHouseContainer.isRunning(), "ClickHouse must be running");
        jdbcUrl = "jdbc:clickhouse://" + clickHouseContainer.getHost()
                + ":" + clickHouseContainer.getMappedPort(CLICKHOUSE_HTTP_PORT)
                + "/" + DB_NAME + "?user=" + DB_USER + "&password=" + DB_PASSWORD;
        spillDir = tempDir.resolve("spill");
        Path logFolder = Files.createDirectories(tempDir.resolve("logs"));
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);

        settings = mock(EventLogExporterSettings.class);
        positionReader = mock(EventLogPositionReader.class);
        readerFactory = mock(EventLogReaderFactory.class);
        logger = mock(Logger.class);

        when(settings.getLogFolder()).thenReturn(logFolder.toString());
        when(settings.getPortion()).thenReturn(5);
        when(settings.getWritingMaxDop()).thenReturn(2);
        when(settings.getCollectedFactor()).thenReturn(2);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(1);
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(5);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(50L);
    }

    @AfterEach
    void tearDown() {
        // static container; per-test temp resources cleaned by @TempDir
    }

    @Test
    @Timeout(60)
    void cursorHeldDuringOutageThenAdvancesOnReplay() throws Exception {
        int totalItems = 20;
        String qual = "rpoq_replay_0001"; // unique per test → isolates cursor row & data count
        AtomicBoolean storageDown = new AtomicBoolean(true);

        try (var realCh = ClickHouseStorage.builder(jdbcUrl).storageQualifier(qual).logger(LOGGER).build()) {
            var primary = new FailableWriter(realCh, storageDown);
            doAnswer(_ -> realCh.readEventLogPositionAsync()).when(positionReader).readEventLogPositionAsync();
            resumeAwareReader(totalItems);

            try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
                 var replayService = new SpillReplayService(spillWriter, primary,
                         () -> storageDown.get() ? CircuitBreaker.State.OPEN : CircuitBreaker.State.CLOSED,
                         1, DESTINATION, metrics);
                 var fallback = new FallbackEventLogWriter(primary, spillWriter, replayService, metrics, DESTINATION)) {

                var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                        logger, metrics, context());
                AtomicBoolean token = new AtomicBoolean(false);
                Thread thread = startInBackground(exporter, token);

                // Down: everything spills, the durable cursor in ClickHouse stays empty (held).
                await().atMost(20, SECONDS).until(() -> totalSpilledItems(spillWriter) == totalItems);
                assertNull(realCh.readEventLogPositionAsync().get(),
                        "durable ClickHouse cursor must not advance past spilled data");

                // Recover: replay drains the spill, the cursor advances and all data lands in ClickHouse.
                storageDown.set(false);
                await().atMost(25, SECONDS).until(() -> spillWriter.getPendingFileCount() == 0);
                await().atMost(15, SECONDS).until(() -> {
                    EventLogPosition p = realCh.readEventLogPositionAsync().get();
                    return p != null && p.getId() == totalItems;
                });

                token.set(true);
                thread.join(5000);
                exporter.close();
            }
        }

        assertEquals(totalItems, countRows("EventLogItems", qual),
                "all spilled items must be replayed into ClickHouse");
    }

    @Test
    @Timeout(60)
    void spillLostBeforeReplayKeepsCursorHeldSoRestartReReads() throws Exception {
        int totalItems = 15;
        String qual = "rpoq_lost_0002"; // unique per test → isolates cursor row & data count

        // Run 1 — storage down: all items spill, durable cursor held; then we LOSE the spill files
        // (simulated disk loss) before any replay.
        AtomicBoolean storageDown = new AtomicBoolean(true);
        try (var realCh = ClickHouseStorage.builder(jdbcUrl).storageQualifier(qual).logger(LOGGER).build()) {
            var primary = new FailableWriter(realCh, storageDown);
            doAnswer(_ -> realCh.readEventLogPositionAsync()).when(positionReader).readEventLogPositionAsync();
            resumeAwareReader(totalItems);

            try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
                 var replayService = new SpillReplayService(spillWriter, primary,
                         () -> CircuitBreaker.State.OPEN, 1, DESTINATION, metrics);
                 var fallback = new FallbackEventLogWriter(primary, spillWriter, replayService, metrics, DESTINATION)) {

                var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                        logger, metrics, context());
                AtomicBoolean token = new AtomicBoolean(false);
                Thread thread = startInBackground(exporter, token);
                await().atMost(20, SECONDS).until(() -> totalSpilledItems(spillWriter) == totalItems);
                assertNull(realCh.readEventLogPositionAsync().get(), "cursor must be held during outage");
                token.set(true);
                thread.join(5000);
                exporter.close();
            }

            // Disk loss: drop every spill file before it could be replayed.
            deleteSpillFiles();
            assertNull(realCh.readEventLogPositionAsync().get(),
                    "after losing un-replayed spill, the durable cursor must still be held (no silent advance)");
        }

        // Run 2 — storage healthy: the exporter resumes from the (held) cursor and re-reads from source,
        // so no data is permanently lost.
        AtomicBoolean storageUp = new AtomicBoolean(false);
        try (var realCh = ClickHouseStorage.builder(jdbcUrl).storageQualifier(qual).logger(LOGGER).build()) {
            var primary = new FailableWriter(realCh, storageUp);
            doAnswer(_ -> realCh.readEventLogPositionAsync()).when(positionReader).readEventLogPositionAsync();
            resumeAwareReader(totalItems);

            try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
                 var replayService = new SpillReplayService(spillWriter, primary,
                         () -> CircuitBreaker.State.CLOSED, 1, DESTINATION, metrics);
                 var fallback = new FallbackEventLogWriter(primary, spillWriter, replayService, metrics, DESTINATION)) {

                var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                        logger, metrics, context());
                AtomicBoolean token = new AtomicBoolean(false);
                Thread thread = startInBackground(exporter, token);
                await().atMost(25, SECONDS).until(() -> {
                    EventLogPosition p = realCh.readEventLogPositionAsync().get();
                    return p != null && p.getId() == totalItems;
                });
                token.set(true);
                thread.join(5000);
                exporter.close();
            }
        }

        assertEquals(totalItems, countRows("EventLogItems", qual),
                "restart must re-read the lost events from source — no permanent loss");
    }

    @Test
    @Timeout(60)
    void healthyStorageWritesDirectlyWithoutSpill() throws Exception {
        int totalItems = 20;
        String qual = "rpoq_healthy003"; // unique per test → isolates cursor row & data count
        AtomicBoolean storageUp = new AtomicBoolean(false); // never down

        try (var realCh = ClickHouseStorage.builder(jdbcUrl).storageQualifier(qual).logger(LOGGER).build()) {
            var primary = new FailableWriter(realCh, storageUp);
            doAnswer(_ -> realCh.readEventLogPositionAsync()).when(positionReader).readEventLogPositionAsync();
            resumeAwareReader(totalItems);

            try (var spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
                 var replayService = new SpillReplayService(spillWriter, primary,
                         () -> CircuitBreaker.State.CLOSED, 1, DESTINATION, metrics);
                 var fallback = new FallbackEventLogWriter(primary, spillWriter, replayService, metrics, DESTINATION)) {

                var exporter = new EventLogExporter(settings, fallback, positionReader, readerFactory,
                        logger, metrics, context());
                AtomicBoolean token = new AtomicBoolean(false);
                Thread thread = startInBackground(exporter, token);
                await().atMost(25, SECONDS).until(() -> {
                    EventLogPosition p = realCh.readEventLogPositionAsync().get();
                    return p != null && p.getId() == totalItems;
                });
                token.set(true);
                thread.join(5000);
                exporter.close();

                assertEquals(0, spillWriter.getPendingFileCount(), "healthy storage must not spill");
            }
        }

        assertEquals(totalItems, countRows("EventLogItems", qual), "all items written directly to ClickHouse");
        assertEquals(0L, (long) registry.find("onec.log.events.spilled.exported").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum(), "no spill metric expected");
    }

    // --- helpers -----------------------------------------------------------------------------------

    /** Wraps a real storage: write fails (retryably → spills) while {@code down}; cursor I/O always real. */
    private static final class FailableWriter implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter {
        private final ClickHouseStorage delegate;
        private final AtomicBoolean down;

        FailableWriter(ClickHouseStorage delegate, AtomicBoolean down) {
            this.delegate = delegate;
            this.down = down;
        }

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            if (down.get()) {
                return CompletableFuture.failedFuture(new StorageException("ClickHouse write path down"));
            }
            return delegate.writeEventLogDataAsync(entities);
        }

        @Override
        public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
            return delegate.readEventLogPositionAsync();
        }

        @Override
        public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
            return delegate.saveEventLogPositionAsync(position);
        }

        @Override
        public void close() {
            // delegate closed by the test's try-with-resources
        }
    }

    /** Reader factory that resumes from the supplied position: produces ids {@code start+1 .. total}. */
    private void resumeAwareReader(int totalItems) {
        when(readerFactory.createReader(any(), any())).thenAnswer(inv -> {
            EventLogPosition resume = inv.getArgument(1);
            long start = resume == null ? 0L : resume.getId();
            EventLogReader reader = mock(EventLogReader.class);
            AtomicInteger next = new AtomicInteger((int) start);
            when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
                int id = next.incrementAndGet();
                if (id <= totalItems) {
                    return TestDataGenerator.builder()
                            .id(id)
                            .fileName("00000001.lgp")
                            .endPosition(id * 10L)
                            .lgfEndPosition(id)
                            .build();
                }
                return null;
            });
            return reader;
        });
    }

    private static ExportContext context() {
        return new ExportContext("exp-rpo-ch", "TestDB", "00000001.lgp", StorageType.CLICKHOUSE);
    }

    private static int totalSpilledItems(DiskSpillWriter spillWriter) throws IOException {
        int sum = 0;
        for (Path file : spillWriter.listSpillFiles()) {
            sum += spillWriter.read(file).size();
        }
        return sum;
    }

    private void deleteSpillFiles() throws IOException {
        try (var stream = Files.list(spillDir)) {
            for (Path p : stream.toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static Thread startInBackground(EventLogExporter exporter, AtomicBoolean token) {
        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected on shutdown.
            }
        });
        thread.start();
        return thread;
    }

    private long countRows(String table, String qualifier) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT count(*) FROM " + table + " WHERE StorageQualifier = ?")) {
            ps.setString(1, qualifier);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }
}
