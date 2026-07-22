package com.onec.log.exporter.clickhouse;

import com.onec.log.testkit.TestContainerImages;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.SQLException;
import java.time.Duration;

@Testcontainers
class ClickHouseClientReproduceIntegrationTest {

    private static final int CLICKHOUSE_PORT = 8123;
    private static final String DB_PASSWORD = "test";

    @SuppressWarnings("resource") // Managed by Testcontainers @Container lifecycle
    @Container
    static final GenericContainer<?> clickHouseContainer = new GenericContainer<>(
            TestContainerImages.clickhouse()
    )
            .withExposedPorts(CLICKHOUSE_PORT)
            .withEnv("CLICKHOUSE_DB", "default")
            .withEnv("CLICKHOUSE_USER", "default")
            .withEnv("CLICKHOUSE_PASSWORD", DB_PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .waitingFor(
                Wait.forHttp("/ping")
                    .forPort(CLICKHOUSE_PORT)
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(60))
            );

    @Test
    void testProblematicConnectionString() throws SQLException {
        String host = clickHouseContainer.getHost();
        Integer port = clickHouseContainer.getMappedPort(CLICKHOUSE_PORT);

        // Generate "complex" string with real coordinates and Database parameter
        // The intention is that Database=system should override /default or be picked up
        String input = String.format("jdbc:clickhouse://%s:%d/default;Database=system;Password=%s;", host, port, DB_PASSWORD);

        System.out.println("Testing input: " + input);

        // Check extraction
        String dbName = ClickHouseClient.extractDatabaseName(input);
        Assertions.assertEquals("system", dbName);

        // Check connection
        try (ClickHouseClient client = new ClickHouseClient(input)) {
             System.out.println("Client created successfully");
             // Verify we actually connected to 'system'
             Assertions.assertEquals("system", client.getDatabaseName());

             java.sql.Connection conn = client.getConnection();
             String currentDb = conn.getSchema();
             if (currentDb == null || currentDb.isEmpty()) {
                 currentDb = conn.getCatalog();
             }
             Assertions.assertEquals("system", currentDb);
        }
    }

    @Test
    void isHealthyReturnsTrueForLiveConnection() {
        String input = String.format("jdbc:clickhouse://%s:%d/default;Password=%s;",
                clickHouseContainer.getHost(), clickHouseContainer.getMappedPort(CLICKHOUSE_PORT), DB_PASSWORD);
        try (ClickHouseClient client = new ClickHouseClient(input)) {
            Assertions.assertTrue(client.isHealthy(),
                    "isHealthy() must succeed against a running ClickHouse container");
        }
    }

    /**
     * Releases the shared HikariCP pools created during this class so they do not
     * outlive the Testcontainers instance ({@link ClickHouseClient#closeAllPools()}).
     */
    @AfterAll
    static void closeClickHousePools() {
        ClickHouseClient.closeAllPools();
    }
}
