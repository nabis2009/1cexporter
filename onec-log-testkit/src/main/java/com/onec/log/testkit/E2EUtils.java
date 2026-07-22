package com.onec.log.testkit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.Set;

public class E2EUtils {

    private static final Logger log = LoggerFactory.getLogger(E2EUtils.class);
    private static final Set<String> ALLOWED_SCHEMAS = Set.of("default", "");

    private E2EUtils() {
        throw new UnsupportedOperationException("Utility class");
    }

    // Visible for testing
    static void validateTableName(String tableName) {
        if (tableName == null || tableName.isEmpty()) {
            throw new IllegalArgumentException("Table name cannot be null or empty");
        }
        if (!tableName.matches("^[a-zA-Z0-9_.]+$")) {
            throw new IllegalArgumentException("Invalid table name: " + tableName);
        }
        String schema = "";
        if (tableName.contains(".")) {
            String[] parts = tableName.split("\\.", 2);
            schema = parts[0];
        }
        if (!ALLOWED_SCHEMAS.contains(schema)) {
            throw new IllegalArgumentException("Schema not allowed: " + schema);
        }
    }

    public static int countClickHouseRows(String jdbcUrl, String tableName) throws SQLException {
        return countClickHouseRows(jdbcUrl, tableName, null, null);
    }

    @SuppressWarnings("java:S2077") // Table name validated by validateTableName() - only [a-zA-Z0-9_.] allowed
    public static int countClickHouseRows(String jdbcUrl, String tableName, String user, String password) throws SQLException {
        validateTableName(tableName);

        Properties props = new Properties();
        if (user != null) {
            props.setProperty("user", user);
        }
        if (password != null) {
            props.setProperty("password", password);
        }

        try (Connection conn = DriverManager.getConnection(jdbcUrl, props);
             Statement stmt = conn.createStatement()) {
            
            if (log.isDebugEnabled()) {
                log.debug("Checking table: {} at {}", tableName, jdbcUrl);
                try (ResultSet rsTables = stmt.executeQuery("SHOW TABLES")) {
                    log.debug("Available tables:");
                    while (rsTables.next()) {
                        log.debug(" - {}", rsTables.getString(1));
                    }
                }
            }

            try (ResultSet rs = stmt.executeQuery("SELECT count() FROM " + tableName)) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
                throw new SQLException("COUNT query returned no rows for table: " + tableName);
            }
        }
    }
}
