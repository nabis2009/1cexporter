package com.onec.log.exporter.clickhouse;

import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestContainerImages;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.containers.wait.strategy.Wait;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Testcontainers
class ClickHouseE2ETest {

    private static final Logger logger = LoggerFactory.getLogger(ClickHouseE2ETest.class);
    private static final int CLICKHOUSE_PORT = 8123; // HTTP порт
    private static final int CLICKHOUSE_NATIVE_PORT = 9000; // Нативный порт (для JDBC по умолчанию)
    private static final String DB_NAME = "default";
    private static final String DB_USER = "default";
    private static final String DB_PASSWORD = "test";

    // Используем GenericContainer вместо ClickHouseContainer для полного контроля
    @SuppressWarnings("resource") // Lifecycle управляется аннотацией @Container из Testcontainers
    @Container
    static final GenericContainer<?> clickHouseContainer = new GenericContainer<>(
            TestContainerImages.clickhouse()
    )
            .withExposedPorts(CLICKHOUSE_PORT, CLICKHOUSE_NATIVE_PORT)
            .withEnv("CLICKHOUSE_DB", "default")
            .withEnv("CLICKHOUSE_USER", "default")
            .withEnv("CLICKHOUSE_PASSWORD", "test")
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            // Ждем HTTP ответа 200 OK на /ping
            .waitingFor(
                Wait.forHttp("/ping")
                    .forPort(CLICKHOUSE_PORT)
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(60))
            );

    @Test
    void shouldWriteAndReadData() throws Exception {
        // Получаем URL только ПОСЛЕ того, как wait strategy отработала
        String host = clickHouseContainer.getHost();
        Integer port = clickHouseContainer.getMappedPort(CLICKHOUSE_PORT);

        String jdbcUrl = "jdbc:clickhouse://" + host + ":" + port + "/" + DB_NAME;
        // Добавляем параметры подключения
        String connectionUrl = String.format("%s?user=%s&password=%s", jdbcUrl, DB_USER, DB_PASSWORD);

        logger.info("Connecting to ClickHouse at: {}", connectionUrl);

        try (var storage = ClickHouseStorage.builder(connectionUrl).logger(logger).build()) {
            EventLogItem item = TestDataGenerator.builder()
                    .id(1L)
                    .dateTime(LocalDateTime.now())
                    .fileName("test.lgp")
                    .endPosition(100L)
                    .lgfEndPosition(200L)
                    .userUuid(UUID.randomUUID().toString())
                    .user("Test User")
                    .event("Test Event")
                    .build();

            // Act
            storage.writeEventLogDataAsync(List.of(item)).join();

            // Assert
            // Use 'default' user and empty password for verification
            try (Connection conn = DriverManager.getConnection(connectionUrl)) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT count(*) FROM EventLogItems")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            long count = rs.getLong(1);
                            // Expecting 1 record: 1 data item. Cursor is in a separate table.
                            Assertions.assertEquals(1, count, "Expected 1 item but found " + count);
                        } else {
                            Assertions.fail("No result from count query");
                        }
                    }
                }
            }
        }
    }
}
