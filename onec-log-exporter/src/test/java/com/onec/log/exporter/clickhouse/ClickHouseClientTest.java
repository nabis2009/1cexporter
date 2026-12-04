package com.onec.log.exporter.clickhouse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ClickHouseClientTest {

    @Test
    @DisplayName("extractDatabaseName should correctly parse database name from various connection string formats")
    void extractDatabaseName() {
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://localhost:8123/mydb"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://localhost:8123/mydb?param=val"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://host:8123/mydb/table"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("Database=mydb;Host=localhost"));
        assertEquals("default", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://localhost:8123/"));
        assertEquals("default", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://localhost:8123"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("  jdbc:clickhouse://localhost:8123/mydb"));
    }

    @Test
    @DisplayName("extractDatabaseName should parse HTTPS and short prefix URLs")
    void extractDatabaseName_httpsAndShortPrefixes() {
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse:https://host:8443/mydb"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse:http://host:8123/mydb"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:ch://host:8123/mydb"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:ch:http://host:8123/mydb"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:ch:https://host:8443/mydb"));
        assertEquals("mydb", ClickHouseClient.extractDatabaseName("jdbc:clickhouse:https://host:8443/mydb?sslmode=none"));
        assertEquals("default", ClickHouseClient.extractDatabaseName("jdbc:ch:https://host:8443/"));
        assertEquals("default", ClickHouseClient.extractDatabaseName("jdbc:ch:https://host:8443"));
    }

    @Test
    @DisplayName("detectJdbcPrefix should recognize all supported JDBC URL formats")
    void detectJdbcPrefix() {
        assertEquals("jdbc:clickhouse://", ClickHouseClient.detectJdbcPrefix("jdbc:clickhouse://host:8123/db"));
        assertEquals("jdbc:clickhouse:http://", ClickHouseClient.detectJdbcPrefix("jdbc:clickhouse:http://host:8123/db"));
        assertEquals("jdbc:clickhouse:https://", ClickHouseClient.detectJdbcPrefix("jdbc:clickhouse:https://host:8443/db"));
        assertEquals("jdbc:ch://", ClickHouseClient.detectJdbcPrefix("jdbc:ch://host:8123/db"));
        assertEquals("jdbc:ch:http://", ClickHouseClient.detectJdbcPrefix("jdbc:ch:http://host:8123/db"));
        assertEquals("jdbc:ch:https://", ClickHouseClient.detectJdbcPrefix("jdbc:ch:https://host:8443/db"));
        assertNull(ClickHouseClient.detectJdbcPrefix("jdbc:mysql://host:3306/db"));
        assertNull(ClickHouseClient.detectJdbcPrefix("invalid"));
    }

    @Test
    @DisplayName("maskSecrets should mask password and key_store_password values")
    void maskSecrets() {
        assertEquals(
                "jdbc:clickhouse:https://host:8443/db?user=default&password=***",
                ClickHouseClient.maskSecrets("jdbc:clickhouse:https://host:8443/db?user=default&password=secret123"));
        assertEquals(
                "jdbc:clickhouse://host:8123;User=admin;Password=***;Database=test;",
                ClickHouseClient.maskSecrets("jdbc:clickhouse://host:8123;User=admin;Password=MyP@ss;Database=test;"));
        assertEquals(
                "trust_store=/path.jks;key_store_password=***;key_store_type=JKS;",
                ClickHouseClient.maskSecrets("trust_store=/path.jks;key_store_password=secret;key_store_type=JKS;"));
        assertNull(ClickHouseClient.maskSecrets(null));
        assertEquals("jdbc:clickhouse://host:8123/db",
                ClickHouseClient.maskSecrets("jdbc:clickhouse://host:8123/db"));
    }

    @ParameterizedTest(name = "[{index}] valid database name: \"{0}\"")
    @ValueSource(strings = {
            "mydb",
            "my_db",
            "my-db",
            "my.db",
            "1c_accounting",
            "1c-accounting",
            "123",
            "a",
            "_private",
            "test-db-2024",
            "db.with.dots",
            "DB_NAME"
    })
    @DisplayName("validateDatabaseName should accept valid names with hyphens, dots, and leading digits")
    void validateDatabaseName_validNames(String name) {
        assertDoesNotThrow(() -> ClickHouseClient.validateDatabaseName(name));
    }

    @ParameterizedTest(name = "[{index}] invalid database name: \"{0}\"")
    @ValueSource(strings = {
            "db;name",
            "db&name",
            "db?name",
            "db=name",
            "db`name",
            "db\"name",
            "db name",
            "db\nname",
            "-starts-with-hyphen",
            ".starts-with-dot",
            "ends-with-dot.",
            "ends-with-hyphen-",
            "a."
    })
    @DisplayName("validateDatabaseName should reject names with special characters")
    void validateDatabaseName_invalidNames(String name) {
        assertThrows(IllegalArgumentException.class,
                () -> ClickHouseClient.validateDatabaseName(name));
    }

    @Test
    @DisplayName("buildJdbcUrl нормализует ;-форму конфигурации в JDBC-URL")
    void buildJdbcUrl_normalizesSemicolonForm() {
        // Именно это отделяет строку из конфигурации от того, что понимает драйвер: разбор ';',
        // отбрасывание дублирующего Database= и подстановка целевой базы в путь.
        assertEquals("jdbc:clickhouse://host:8123/logs?user=default&password=secret",
                ClickHouseClient.buildJdbcUrl(
                        "jdbc:clickhouse://host:8123;User=default;Password=secret;Database=other;", "logs"));
    }

    @Test
    @DisplayName("buildJdbcUrl нормализует backslash-пути в trust_store")
    void buildJdbcUrl_normalizesBackslashesInPathValues() {
        // Без нормализации драйвер падает на URISyntaxException, поэтому health, собирающий свой
        // JDBC-URL мимо ClickHouseClient, обязан пользоваться этим же методом.
        String url = ClickHouseClient.buildJdbcUrl(
                "jdbc:clickhouse:https://host:8443;trust_store=C:\\certs\\ca.jks;", "logs");

        assertEquals("jdbc:clickhouse:https://host:8443/logs?trust_store=C:/certs/ca.jks", url);
    }

    @Test
    @DisplayName("hasDatabaseInUrl отличает явную базу от подставленной по умолчанию")
    void hasDatabaseInUrl_distinguishesExplicitDatabase() {
        // extractDatabaseName при отсутствии базы возвращает "default", а не null — сравнение с null
        // было мёртвой веткой в health-индикаторе.
        assertTrue(ClickHouseClient.hasDatabaseInUrl("jdbc:clickhouse://host:8123/logs"));
        assertTrue(ClickHouseClient.hasDatabaseInUrl("jdbc:clickhouse://host:8123;Database=logs;"));
        assertFalse(ClickHouseClient.hasDatabaseInUrl("jdbc:clickhouse://host:8123"));
        assertEquals("default", ClickHouseClient.extractDatabaseName("jdbc:clickhouse://host:8123"));
    }

    @Test
    @DisplayName("validateDatabaseName should reject null and blank names")
    void validateDatabaseName_nullAndBlank() {
        assertThrows(IllegalArgumentException.class,
                () -> ClickHouseClient.validateDatabaseName(null));
        assertThrows(IllegalArgumentException.class,
                () -> ClickHouseClient.validateDatabaseName(""));
        assertThrows(IllegalArgumentException.class,
                () -> ClickHouseClient.validateDatabaseName("   "));
    }

    @ParameterizedTest
    @DisplayName("encodeConnectionStringValue: закодированное значение состоит только из безопасных символов")
    @ValueSource(strings = {
            "pass;word", "p=a&s?s", "a%b", "a+b", "a b", "a#b", "a\\b", "a\"b", "a<b>", "a{b}",
            "a|b", "a^b", "a`b", "пароль", "парольX;1",
            "C:\\Сертификаты\\ca.p12"
    })
    void encodeConnectionStringValue_emitsOnlySafeCharacters(String raw) {
        String encoded = ClickHouseClient.encodeConnectionStringValue(raw);

        // Разделители нашего парсера, символы, на которых URI-парсер драйвера бросает Invalid URI,
        // и '#', который молча обрезает значение вместе со всеми параметрами после него.
        assertTrue(encoded.matches("[A-Za-z0-9\\-._~/:%]*"),
                "encoded value contains a character that breaks one of the two parsers: " + encoded);
    }

    @ParameterizedTest
    @DisplayName("encodeConnectionStringValue: значение восстанавливается UTF-8 percent-декодированием")
    @ValueSource(strings = {
            "pass;word", "p;a=s&w%o+r d", "a#b", "a\\b", "a\"b",
            "пароль", "парольX;1",
            "C:/Сертификаты/ca.p12"
    })
    void encodeConnectionStringValue_isReversible(String raw) {
        String encoded = ClickHouseClient.encodeConnectionStringValue(raw);

        // Драйвер декодирует параметры именно так (проверено на ClickHouseJdbcUrlParser 0.9.6):
        // %D0%BF собирается обратно в UTF-8, а сырой '+' превратился бы в пробел.
        assertEquals(raw, URLDecoder.decode(encoded, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("encodeConnectionStringValue: обычный путь и пароль остаются читаемыми")
    void encodeConnectionStringValue_leavesOrdinaryValuesIntact() {
        assertEquals("/etc/ssl/certs/ca.p12", ClickHouseClient.encodeConnectionStringValue("/etc/ssl/certs/ca.p12"));
        assertEquals("C:/certs/ca.jks", ClickHouseClient.encodeConnectionStringValue("C:/certs/ca.jks"));
        assertEquals("Secret-Pass_1.0~x", ClickHouseClient.encodeConnectionStringValue("Secret-Pass_1.0~x"));
    }
}
