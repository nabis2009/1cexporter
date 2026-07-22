package com.onec.log.testkit;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SuppressWarnings({"java:S1118", "java:S2068", "resource"})
public abstract class AbstractClickHouseE2ETest {

    private static final int CLICKHOUSE_PORT = 8123;
    private static final int CLICKHOUSE_NATIVE_PORT = 9000;
    private static final String CLICKHOUSE_DATABASE = "default";
    protected static final String CLICKHOUSE_TEST_USERNAME = CLICKHOUSE_DATABASE;
    protected static final String CLICKHOUSE_TEST_PASSWORD = "test";

    @Container
    protected static final GenericContainer<?> clickHouseContainer = new GenericContainer<>(TestContainerImages.clickhouse())
            .withExposedPorts(CLICKHOUSE_PORT, CLICKHOUSE_NATIVE_PORT)
            .withEnv("CLICKHOUSE_DB", CLICKHOUSE_DATABASE)
            .withEnv("CLICKHOUSE_PASSWORD", CLICKHOUSE_TEST_PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .waitingFor(Wait.forHttp("/ping").forPort(CLICKHOUSE_PORT).forStatusCode(200));

    protected static String getClickHouseJdbcUrl() {
        if (!clickHouseContainer.isRunning()) {
            throw new IllegalStateException("ClickHouse container is not running");
        }
        return "jdbc:clickhouse://" + clickHouseContainer.getHost() + ":" + clickHouseContainer.getMappedPort(CLICKHOUSE_PORT) + "/" + CLICKHOUSE_DATABASE;
    }

    protected static String getClickHouseJdbcUrlWithoutDatabase() {
        if (!clickHouseContainer.isRunning()) {
            throw new IllegalStateException("ClickHouse container is not running");
        }
        return "jdbc:clickhouse://" + clickHouseContainer.getHost() + ":" + clickHouseContainer.getMappedPort(CLICKHOUSE_PORT);
    }

}
