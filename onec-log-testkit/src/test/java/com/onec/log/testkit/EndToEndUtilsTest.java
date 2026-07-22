package com.onec.log.testkit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("E2EUtils")
class EndToEndUtilsTest {

    @Nested
    @DisplayName("validateTableName")
    class ValidateTableNameTest {

        @ParameterizedTest
        @NullAndEmptySource
        @DisplayName("should reject null and empty table names")
        void shouldRejectNullAndEmpty(String tableName) {
            assertThrows(IllegalArgumentException.class, () -> E2EUtils.validateTableName(tableName));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "EventLogItems",
                "default.EventLogItems",
                ".EventLogCursors",
                "my_table_123"
        })
        @DisplayName("should accept valid table names")
        void shouldAcceptValidTableNames(String tableName) {
            assertDoesNotThrow(() -> E2EUtils.validateTableName(tableName));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "table; DROP TABLE users--",
                "table OR 1=1",
                "table\nname",
                "table name",
                "table$name",
                "table`name"
        })
        @DisplayName("should reject SQL injection attempts and invalid characters")
        void shouldRejectSqlInjectionAttempts(String tableName) {
            var ex = assertThrows(IllegalArgumentException.class, () -> E2EUtils.validateTableName(tableName));
            assertTrue(ex.getMessage().contains("Invalid table name"));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "system.EventLogItems",
                "information_schema.tables"
        })
        @DisplayName("should reject non-allowed schemas")
        void shouldRejectNonAllowedSchemas(String tableName) {
            var ex = assertThrows(IllegalArgumentException.class, () -> E2EUtils.validateTableName(tableName));
            assertTrue(ex.getMessage().contains("Schema not allowed"));
        }
    }

    @Nested
    @DisplayName("countClickHouseRows")
    class CountClickHouseRowsTest {

        @Test
        @DisplayName("should reject invalid table name")
        void shouldRejectInvalidTableName() {
            assertThrows(IllegalArgumentException.class,
                    () -> E2EUtils.countClickHouseRows("jdbc:clickhouse://localhost:8123/default", "table; DROP TABLE"));
        }

        @Test
        @DisplayName("should throw SQLException for unreachable URL")
        void shouldThrowForUnreachableUrl() {
            assertThrows(SQLException.class,
                    () -> E2EUtils.countClickHouseRows("jdbc:clickhouse://localhost:19999/default", "EventLogItems"));
        }
    }
}
