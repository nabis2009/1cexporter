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
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Upgrade-path regression for release 2.5: a ClickHouse instance created by a pre-2.5 exporter has
 * {@code EventLogItems}/{@code EventLogCursors} tables WITHOUT the {@code StorageQualifier} column.
 * Because schema creation uses {@code CREATE TABLE IF NOT EXISTS} (a no-op on existing tables) while
 * {@code ClickHouseStorage} unconditionally references {@code StorageQualifier} in every INSERT/SELECT,
 * the upgrade would otherwise fail with "Unknown column StorageQualifier" on the first write/read.
 *
 * <p>Verifies that {@code ClickHouseSchemaManager} now runs {@code ALTER TABLE … ADD COLUMN IF NOT
 * EXISTS StorageQualifier …} after the create, so the legacy table is migrated in place:
 * <ul>
 *   <li>M1 — a data write against the legacy data table succeeds and the rows are queryable;</li>
 *   <li>M2 — the {@code StorageQualifier} column now exists in both the data and cursor tables;</li>
 *   <li>M3 — a legacy cursor row (saved with the pre-2.5 schema, hence the default qualifier {@code ''})
 *       is still resumable, so the exporter continues from the saved position instead of re-reading.</li>
 * </ul>
 * The fresh-table E2E tests ({@code IsolationClickHouseE2ETest}, {@code RpoClickHouseE2ETest}) never
 * exercise this branch because they let the storage create the tables from scratch.
 */
@Testcontainers
class LegacyStorageQualifierMigrationClickHouseE2ETest {

    private static final Logger LOGGER = LoggerFactory.getLogger(LegacyStorageQualifierMigrationClickHouseE2ETest.class);
    private static final int CLICKHOUSE_HTTP_PORT = 8123;
    private static final int CLICKHOUSE_NATIVE_PORT = 9000;
    private static final String DB_NAME = "default";
    private static final String DB_USER = "default";
    private static final String DB_PASSWORD = "test";

    /** Pre-2.5 data table: the 24-column shape, no {@code StorageQualifier}. */
    private static final String LEGACY_DATA_TABLE_DDL =
            "CREATE TABLE EventLogItems ("
                    + " FileName LowCardinality(String),"
                    + " EndPosition Int64,"
                    + " LgfEndPosition Int64,"
                    + " Id Int64,"
                    + " DateTime DateTime64(6, 'UTC'),"
                    + " TransactionStatus LowCardinality(String),"
                    + " TransactionDate DateTime64(6, 'UTC'),"
                    + " TransactionNumber Int64,"
                    + " UserUuid LowCardinality(String),"
                    + " User LowCardinality(String),"
                    + " Computer LowCardinality(String),"
                    + " Application LowCardinality(String),"
                    + " Connection Int64,"
                    + " Event LowCardinality(String),"
                    + " Severity LowCardinality(String),"
                    + " Comment String,"
                    + " MetadataUuid String,"
                    + " Metadata LowCardinality(String),"
                    + " Data String,"
                    + " DataPresentation String,"
                    + " Server LowCardinality(String),"
                    + " MainPort Int32,"
                    + " AddPort Int32,"
                    + " Session Int64"
                    + " ) ENGINE = MergeTree() PARTITION BY (toYYYYMM(DateTime)) ORDER BY (DateTime, EndPosition)";

    /** Pre-2.5 cursor table: legacy {@code ReplacingMergeTree(Updated)} engine, no {@code StorageQualifier}. */
    private static final String LEGACY_CURSOR_TABLE_DDL =
            "CREATE TABLE EventLogCursors ("
                    + " LockChar LowCardinality(String) DEFAULT 'X',"
                    + " FileName String,"
                    + " EndPosition Int64,"
                    + " LgfEndPosition Int64,"
                    + " Id Int64,"
                    + " Updated DateTime DEFAULT now()"
                    + " ) ENGINE = ReplacingMergeTree(Updated) ORDER BY (LockChar)";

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
    void setUp() throws Exception {
        assertTrue(clickHouseContainer.isRunning(), "ClickHouse must be running");
        jdbcUrl = "jdbc:clickhouse://" + clickHouseContainer.getHost()
                + ":" + clickHouseContainer.getMappedPort(CLICKHOUSE_HTTP_PORT)
                + "/" + DB_NAME + "?user=" + DB_USER + "&password=" + DB_PASSWORD;
        createLegacySchema();
    }

    @Test
    @Timeout(60)
    void legacyTablesWithoutQualifierAreMigratedOnStartupAndWritesSucceed() throws Exception {
        // A legacy cursor row saved by a pre-2.5 exporter (no StorageQualifier column yet).
        seedLegacyCursorRow("legacy.lgp", 42, 42, 7);

        try (var ch = ClickHouseStorage.builder(jdbcUrl).logger(LOGGER).build()) {
            // M1 — writing against the pre-2.5 data table succeeds (column added by ALTER on ensureSchema).
            ch.writeEventLogDataAsync(batch(4)).get(30, TimeUnit.SECONDS);

            // M3 — the legacy cursor row (default qualifier '') is still resumable.
            EventLogPosition resumed = ch.readEventLogPositionAsync().get(30, TimeUnit.SECONDS);
            assertNotNull(resumed, "legacy cursor row must be readable after migration");
            assertEquals(7, resumed.getId());
            assertEquals("legacy.lgp", resumed.getFileName());

            // A subsequent save/read round-trips through the migrated cursor table.
            ch.saveEventLogPositionAsync(new EventLogPosition("legacy.lgp", 100, 100, 9)).get(30, TimeUnit.SECONDS);
            EventLogPosition latest = ch.readEventLogPositionAsync().get(30, TimeUnit.SECONDS);
            assertNotNull(latest);
            assertEquals(9, latest.getId());
        }

        // M2 — the migration added StorageQualifier to both tables.
        assertTrue(columnExists("EventLogItems", "StorageQualifier"),
                "ALTER must add StorageQualifier to the legacy data table");
        assertTrue(columnExists("EventLogCursors", "StorageQualifier"),
                "ALTER must add StorageQualifier to the legacy cursor table");

        // Data written after migration is queryable under the default (empty) qualifier.
        assertEquals(4, countItems(""), "migrated data table holds the freshly written rows");
    }

    // --- helpers -----------------------------------------------------------------------------------

    private void createLegacySchema() throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS EventLogItems");
            stmt.execute("DROP TABLE IF EXISTS EventLogCursors");
            stmt.execute(LEGACY_DATA_TABLE_DDL);
            stmt.execute(LEGACY_CURSOR_TABLE_DDL);
        }
    }

    private void seedLegacyCursorRow(String fileName, long endPosition, long lgfEndPosition, long id) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO EventLogCursors (LockChar, FileName, EndPosition, LgfEndPosition, Id) "
                             + "VALUES ('X', ?, ?, ?, ?)")) {
            ps.setString(1, fileName);
            ps.setLong(2, endPosition);
            ps.setLong(3, lgfEndPosition);
            ps.setLong(4, id);
            ps.executeUpdate();
        }
    }

    private boolean columnExists(String table, String column) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT count(*) FROM system.columns WHERE database = ? AND table = ? AND name = ?")) {
            ps.setString(1, DB_NAME);
            ps.setString(2, table);
            ps.setString(3, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getLong(1) > 0;
            }
        }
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

    private static List<EventLogItem> batch(int count) {
        LocalDateTime base = LocalDateTime.of(2024, 6, 15, 10, 0);
        List<EventLogItem> items = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            items.add(TestDataGenerator.builder()
                    .id(i)
                    .fileName("legacy.lgp")
                    .endPosition(i)
                    .lgfEndPosition(i)
                    .dateTime(base.plusMinutes(i))
                    .event("Event_" + i)
                    .build());
        }
        return items;
    }
}
