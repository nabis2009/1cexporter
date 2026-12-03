package com.onec.log.exporter.clickhouse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.regex.Pattern;

public class ClickHouseSchemaManager {

    // ASCII-only character class is intentional for SQL identifier safety (not \w which accepts Unicode)
    @SuppressWarnings({"java:S5869", "java:S6353"})
    private static final Pattern VALID_IDENTIFIER_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    private static final String CREATE_TABLE_TEMPLATE =
        "CREATE TABLE IF NOT EXISTS %s (" +
            " FileName LowCardinality(String)," +
            " EndPosition Int64 Codec(DoubleDelta, LZ4)," +
            " LgfEndPosition Int64 Codec(DoubleDelta, LZ4)," +
            " Id Int64 Codec(DoubleDelta, LZ4)," +
            " DateTime DateTime64(6, 'UTC') Codec(Delta, LZ4)," +
            " TransactionStatus LowCardinality(String)," +
            " TransactionDate DateTime64(6, 'UTC') Codec(Delta, LZ4)," +
            " TransactionNumber Int64 Codec(DoubleDelta, LZ4)," +
            " UserUuid LowCardinality(String)," +
            " \"User\" LowCardinality(String)," +
            " Computer LowCardinality(String)," +
            " Application LowCardinality(String)," +
            " \"Connection\" Int64 Codec(DoubleDelta, LZ4)," +
            " Event LowCardinality(String)," +
            " Severity LowCardinality(String)," +
            " Comment String Codec(ZSTD)," +
            " MetadataUuid String Codec(ZSTD)," +
            " Metadata LowCardinality(String)," +
            " Data String Codec(ZSTD)," +
            " DataPresentation String Codec(ZSTD)," +
            " Server LowCardinality(String)," +
            " MainPort Int32 Codec(DoubleDelta, LZ4)," +
            " AddPort Int32 Codec(DoubleDelta, LZ4)," +
            " Session Int64 Codec(DoubleDelta, LZ4)," +
            // Per-exporter isolation discriminator (ExporterKey#storageQualifier). Lets several info
            // bases that share a databaseName (hence one physical table) be told apart in queries.
            " StorageQualifier LowCardinality(String) DEFAULT ''" +
        " )" +
        " engine = MergeTree()" +
        " PARTITION BY (toYYYYMM(DateTime))" +
        " ORDER BY (DateTime, EndPosition)" +
        " SETTINGS index_granularity = 8192";

    // The cursor is versioned by the monotonic event Id (not wall-clock now()): the exporter
    // persists a gap-free watermark whose Id strictly increases, so ReplacingMergeTree(Id)
    // keeps the highest position on FINAL even if two saves land in the same second. Versioning
    // by a second-granularity timestamp could otherwise drop the newer row on a tie.
    private static final String CREATE_CURSOR_TABLE_TEMPLATE =
        "CREATE TABLE IF NOT EXISTS %s (" +
            " LockChar LowCardinality(String) DEFAULT 'X'," +
            " StorageQualifier LowCardinality(String) DEFAULT ''," +
            " FileName String," +
            " EndPosition Int64," +
            " LgfEndPosition Int64," +
            " Id Int64," +
            " Updated DateTime DEFAULT now()" +
        " )" +
        " ENGINE = ReplacingMergeTree(Id)" +
        // StorageQualifier is part of the sorting/dedup key, so each exporter keeps its own cursor row.
        // Several info bases sharing a databaseName (one physical cursor table) no longer collide.
        " ORDER BY (LockChar, StorageQualifier)";

    // CREATE TABLE IF NOT EXISTS is a no-op for pre-2.5 tables, so the StorageQualifier column added in
    // release 2.5 would be missing — every INSERT/SELECT referencing it then fails with "Unknown column".
    // ALTER ... ADD COLUMN IF NOT EXISTS is idempotent: a no-op on fresh tables, a metadata-only add on
    // legacy ones (existing rows read back the DEFAULT ''). It does not change a legacy cursor table's
    // ORDER BY/engine — that separate degradation stays covered by warnIfLegacyCursorEngine.
    private static final String ALTER_ADD_QUALIFIER_TEMPLATE =
        "ALTER TABLE %s ADD COLUMN IF NOT EXISTS StorageQualifier LowCardinality(String) DEFAULT ''";

    private final Logger logger;
    private final String tableName;

    public ClickHouseSchemaManager(String tableName, Logger logger) {
        this.logger = logger != null ? logger : LoggerFactory.getLogger(ClickHouseSchemaManager.class);
        this.tableName = tableName;
    }

    public void ensureSchema(ClickHouseClient client) throws SQLException {
        ClickHouseClient.validateDatabaseName(client.getDatabaseName());
        String validTableName = validateTableName(tableName);

        String createDbSql = String.format("CREATE DATABASE IF NOT EXISTS `%s`", client.getDatabaseName());
        client.execute(createDbSql);

        String fullTableName = "`" + client.getDatabaseName() + "`.`" + validTableName + "`";
        client.execute(String.format(CREATE_TABLE_TEMPLATE, fullTableName));
        client.execute(String.format(ALTER_ADD_QUALIFIER_TEMPLATE, fullTableName));
        logger.debug("Schema ensured for database {} and table {}", client.getDatabaseName(), validTableName);
    }

    public void ensureCursorSchema(ClickHouseClient client, String cursorTableName) throws SQLException {
        ClickHouseClient.validateDatabaseName(client.getDatabaseName());
        String validCursorTableName = validateTableName(cursorTableName);

        String fullTableName = "`" + client.getDatabaseName() + "`.`" + validCursorTableName + "`";
        client.execute(String.format(CREATE_CURSOR_TABLE_TEMPLATE, fullTableName));
        client.execute(String.format(ALTER_ADD_QUALIFIER_TEMPLATE, fullTableName));
        warnIfLegacyCursorEngine(client, validCursorTableName);
        logger.debug("Cursor schema ensured for table {}", validCursorTableName);
    }

    /**
     * Detects a cursor table created by older releases with {@code ReplacingMergeTree(Updated)}.
     * {@code CREATE TABLE IF NOT EXISTS} does not alter an existing table, so such tables keep
     * versioning by a second-granularity wall-clock timestamp: on a same-second tie FINAL may
     * keep an older watermark. Degradation is safe (gap-free watermarks make an older cursor
     * mean duplicates, never loss), but the table should be migrated to {@code
     * ReplacingMergeTree(Id)} — see docs/RUNBOOKS.md, "ClickHouse cursor table migration".
     */
    private void warnIfLegacyCursorEngine(ClickHouseClient client, String cursorTableName) {
        String sql = "SELECT engine_full FROM system.tables WHERE database = ? AND name = ?";
        try (var conn = client.getConnection();
             var ps = conn.prepareStatement(sql)) {
            ps.setString(1, client.getDatabaseName());
            ps.setString(2, cursorTableName);
            try (var rs = ps.executeQuery()) {
                if (rs.next()) {
                    String engineFull = rs.getString(1);
                    if (engineFull != null && engineFull.startsWith("ReplacingMergeTree(Updated)")) {
                        logger.warn("Cursor table {}.{} uses legacy engine ReplacingMergeTree(Updated); "
                                        + "on a same-second tie the resume position may be slightly stale "
                                        + "(duplicates on restart, no data loss). Migrate it to "
                                        + "ReplacingMergeTree(Id) — see docs/RUNBOOKS.md, "
                                        + "'ClickHouse cursor table migration'.",
                                client.getDatabaseName(), cursorTableName);
                    }
                }
            }
        } catch (SQLException e) {
            logger.debug("Could not inspect cursor table engine for {}.{}: {}",
                    client.getDatabaseName(), cursorTableName, e.getMessage());
        }
    }

    private String validateTableName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Table name cannot be null or blank");
        }
        if (!VALID_IDENTIFIER_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid table name: " + name +
                ". Must start with letter or underscore and contain only alphanumeric characters and underscores");
        }
        return name;
    }
}
