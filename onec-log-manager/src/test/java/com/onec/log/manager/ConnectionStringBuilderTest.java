package com.onec.log.manager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConnectionStringBuilderTest {

    @ParameterizedTest(name = "[{index}] baseUrl=\"{0}\", dbName=\"{1}\" => \"{2}\"")
    @MethodSource("connectionStringTestCases")
    void buildClickHouseConnectionString_variousInputs_returnsExpectedResult(
            String baseUrl, String dbName, String expected) {
        String result = ConnectionStringBuilder.buildClickHouseConnectionString(baseUrl, dbName);
        assertEquals(expected, result);
    }

    static Stream<Arguments> connectionStringTestCases() {
        return Stream.of(
                // No params - adds question mark
                Arguments.of("jdbc:clickhouse://localhost:8123", "myDB",
                        "jdbc:clickhouse://localhost:8123?Database=myDB"),
                // With params using question mark - adds ampersand
                Arguments.of("jdbc:clickhouse://localhost:8123?user=default", "myDB",
                        "jdbc:clickhouse://localhost:8123?user=default&Database=myDB"),
                // With params using semicolon - adds semicolon
                Arguments.of("jdbc:clickhouse://localhost:8123;user=default", "myDB",
                        "jdbc:clickhouse://localhost:8123;user=default;Database=myDB"),
                // Ends with question mark - adds no separator
                Arguments.of("jdbc:clickhouse://localhost:8123?", "myDB",
                        "jdbc:clickhouse://localhost:8123?Database=myDB"),
                // Ends with ampersand - adds no separator
                Arguments.of("jdbc:clickhouse://localhost:8123?user=default&", "myDB",
                        "jdbc:clickhouse://localhost:8123?user=default&Database=myDB"),
                // Ends with semicolon - adds no separator
                Arguments.of("jdbc:clickhouse://localhost:8123;user=default;", "myDB",
                        "jdbc:clickhouse://localhost:8123;user=default;Database=myDB"),
                // Ends with slash - adds question mark
                Arguments.of("jdbc:clickhouse://localhost:8123/", "myDB",
                        "jdbc:clickhouse://localhost:8123/?Database=myDB"),
                // Null base URL - returns only Database param
                Arguments.of(null, "myDB", "Database=myDB")
        );
    }

    @Test
    void buildClickHouseConnectionString_throwsOnNullDatabaseName() {
        assertThrows(IllegalArgumentException.class,
                () -> ConnectionStringBuilder.buildClickHouseConnectionString(
                        "jdbc:clickhouse://localhost", null));
    }

    @Test
    void buildClickHouseConnectionString_throwsOnEmptyDatabaseName() {
        assertThrows(IllegalArgumentException.class,
                () -> ConnectionStringBuilder.buildClickHouseConnectionString(
                        "jdbc:clickhouse://localhost", ""));
    }

    @ParameterizedTest(name = "[{index}] invalid dbName=\"{0}\"")
    @ValueSource(strings = {"db;name", "db&name", "db?name", "db=name"})
    void buildClickHouseConnectionString_throwsOnInvalidCharactersInDatabaseName(String invalidDbName) {
        assertThrows(IllegalArgumentException.class,
                () -> ConnectionStringBuilder.buildClickHouseConnectionString(
                        "jdbc:clickhouse://localhost", invalidDbName));
    }
}
