package com.onec.log.exporter.clickhouse;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Isolation of two exporters that share one ClickHouse database with the same {@code databaseName}
 * (so a single physical {@code EventLogItems}/{@code EventLogCursors} pair) but different
 * {@code storageQualifier} — the foundation feature of release 2.5 (commit 60557d62). Verifies:
 * <ul>
 *   <li>I1 — cursors are isolated: the cursor table key includes {@code StorageQualifier}
 *       ({@code ReplacingMergeTree(Id) ORDER BY (LockChar, StorageQualifier)}) and reads filter by it,
 *       so each exporter keeps its own cursor row;</li>
 *   <li>I2 — data is isolated/attributable: each exporter's rows carry its {@code StorageQualifier},
 *       so the same table holds both sets and a per-qualifier filter returns exactly each exporter's data.</li>
 * </ul>
 */
@Testcontainers
class IsolationClickHouseE2ETest {

    private static final Logger LOGGER = LoggerFactory.getLogger(IsolationClickHouseE2ETest.class);
    private static final int CLICKHOUSE_HTTP_PORT = 8123;
    private static final int CLICKHOUSE_NATIVE_PORT = 9000;
    private static final String DB_NAME = "default";
    private static final String DB_USER = "default";
    private static final String DB_PASSWORD = "test";
    private static final String QUAL_A = "iso_ch_qual_a";
    private static final String QUAL_B = "iso_ch_qual_b";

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

    private String jdbcUrl;

    @BeforeEach
    void setUp() {
        assertTrue(clickHouseContainer.isRunning(), "ClickHouse must be running");
        jdbcUrl = "jdbc:clickhouse://" + clickHouseContainer.getHost()
                + ":" + clickHouseContainer.getMappedPort(CLICKHOUSE_HTTP_PORT)
                + "/" + DB_NAME + "?user=" + DB_USER + "&password=" + DB_PASSWORD;
    }

    @Test
    @Timeout(60)
    void twoExportersSameDatabaseDifferentQualifierAreIsolated() throws Exception {
        try (var chA = ClickHouseStorage.builder(jdbcUrl).storageQualifier(QUAL_A).logger(LOGGER).build();
             var chB = ClickHouseStorage.builder(jdbcUrl).storageQualifier(QUAL_B).logger(LOGGER).build()) {

            chA.writeEventLogDataAsync(batch(5)).get(30, TimeUnit.SECONDS);
            chB.writeEventLogDataAsync(batch(3)).get(30, TimeUnit.SECONDS);

            chA.saveEventLogPositionAsync(new EventLogPosition("fileA.lgp", 50, 50, 5)).get(30, TimeUnit.SECONDS);
            chB.saveEventLogPositionAsync(new EventLogPosition("fileB.lgp", 99, 99, 9)).get(30, TimeUnit.SECONDS);

            // I1 — cursors isolated: each storage reads back only its own row (filtered by qualifier).
            EventLogPosition posA = chA.readEventLogPositionAsync().get(30, TimeUnit.SECONDS);
            EventLogPosition posB = chB.readEventLogPositionAsync().get(30, TimeUnit.SECONDS);
            assertNotNull(posA);
            assertNotNull(posB);
            assertEquals(5, posA.getId());
            assertEquals("fileA.lgp", posA.getFileName());
            assertEquals(9, posB.getId());
            assertEquals("fileB.lgp", posB.getFileName());
        }

        // I2 — data isolated/attributable by StorageQualifier within the shared EventLogItems table.
        assertEquals(5, countItems(QUAL_A), "exporter A's rows must be retrievable by its qualifier");
        assertEquals(3, countItems(QUAL_B), "exporter B's rows must be retrievable by its qualifier");
        assertEquals(8, countItemsTotal(), "both exporters' data coexists in the shared table");
    }

    // --- helpers -----------------------------------------------------------------------------------

    private static List<EventLogItem> batch(int count) {
        LocalDateTime base = LocalDateTime.of(2024, 6, 15, 10, 0);
        List<EventLogItem> items = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            items.add(TestDataGenerator.builder()
                    .id(i)
                    .fileName("shared.lgp")
                    .endPosition(i)
                    .lgfEndPosition(i)
                    .dateTime(base.plusMinutes(i))
                    .event("Event_" + i)
                    .build());
        }
        return items;
    }

    private long countItems(String qualifier) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT count(*) FROM EventLogItems WHERE StorageQualifier = ?")) {
            ps.setString(1, qualifier);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }

    private long countItemsTotal() throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT count(*) FROM EventLogItems WHERE StorageQualifier IN (?, ?)")) {
            ps.setString(1, QUAL_A);
            ps.setString(2, QUAL_B);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }
}
