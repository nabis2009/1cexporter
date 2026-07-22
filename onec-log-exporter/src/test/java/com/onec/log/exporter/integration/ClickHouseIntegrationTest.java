package com.onec.log.exporter.integration;

import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class ClickHouseIntegrationTest {

    private static final String USER = "default";
    private static final String PASSWORD = "test";

    @SuppressWarnings("resource") // Контейнер управляется Testcontainers через @Container
    @Container
    private static final GenericContainer<?> clickHouseContainer = new GenericContainer<>(
            TestContainerImages.clickhouse()
    )
            .withExposedPorts(8123, 9000)
            .withEnv("CLICKHOUSE_DB", "default")
            .withEnv("CLICKHOUSE_USER", "default")
            .withEnv("CLICKHOUSE_PASSWORD", "test")
            .withEnv("CLICKHOUSE_SKIP_USER_SETUP", "1") // Важно для прохождения проверки
            .waitingFor(Wait.forHttp("/ping").forPort(8123).forStatusCode(200));

    private ClickHouseStorage storage;

    @BeforeEach
    void setUp() {
        storage = new ClickHouseStorage(getClickHouseUrl());
    }

    private String getClickHouseUrl() {
        return "jdbc:clickhouse://" + clickHouseContainer.getHost() + ":" + clickHouseContainer.getMappedPort(8123) + "/default?user=" + USER + "&password=" + PASSWORD;
    }

    @AfterEach
    void tearDown() throws Exception {
        if (storage != null) {
            storage.close();
        }
    }

    @Test
    void shouldInsertAndQueryEvents() throws Exception {
        // Arrange
        List<EventLogItem> events = TestDataGenerator.generateBatch(5);

        // Act
        storage.writeEventLogDataAsync(events).join();

        // Assert
        // Use the same connection logic as storage for verification
        try (Connection conn = DriverManager.getConnection(getClickHouseUrl());
             Statement stmt = conn.createStatement()) {

            // Check count
            try (ResultSet rs = stmt.executeQuery("SELECT count(*) FROM EventLogItems")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(5);
            }

            // Check details
            try (ResultSet rsDetails = stmt.executeQuery("SELECT Event FROM EventLogItems ORDER BY DateTime DESC LIMIT 1")) {
                assertThat(rsDetails.next()).isTrue();
                String eventName = rsDetails.getString(1);
                assertThat(eventName).startsWith("Event_");
            }
        }
    }
}