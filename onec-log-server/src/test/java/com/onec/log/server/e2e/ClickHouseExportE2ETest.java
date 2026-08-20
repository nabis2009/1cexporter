package com.onec.log.server.e2e;

import com.onec.log.testkit.AbstractClickHouseE2ETest;
import com.onec.log.testkit.BracketsNodeBuilder;
import com.onec.log.testkit.LogGenerator;
import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
// Контекст закрывается вместе с классом, а не в конце всего прогона. Testcontainers гасит
// ClickHouse сразу после класса, а кэшированный контекст держал бы живым ClickHouseHealthIndicator
// — и его фоновый поток продолжал бы опрашивать мёртвый порт, засыпая лог стек-трейсами
// «com.clickhouse…Client: Retrying.» до конца прогона. Ключ контекста уникален из-за
// @DynamicPropertySource, переиспользовать его всё равно некому, так что закрытие ничего не стоит.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ClickHouseExportE2ETest extends AbstractClickHouseE2ETest {

    private static final String IB_DIR_NAME = "test_ib_dir";
    private static final String IB_NAME = "test_ib";
    private static Path staticTempDir;

    @DynamicPropertySource
    static void dynamicProperties(DynamicPropertyRegistry registry) throws IOException {
        staticTempDir = Files.createDirectories(Paths.get("target/e2e-temp-" + System.currentTimeMillis()).toAbsolutePath());
        
        // Prepare structure
        Path ibPath = staticTempDir.resolve(IB_DIR_NAME);
        Path logFolderPath = ibPath.resolve("1Cv8Log");
        Files.createDirectories(logFolderPath);

        // 1.1 Create 1CV8Clst.lst
        String clstContent = BracketsNodeBuilder.root()
                .add(1)
                .add(1)
                .addNode(n -> n
                        .add(1) // count
                        .addNode(ib -> ib
                                .add(IB_DIR_NAME) // 0: path
                                .add(0).add(0).add(0).add(0)
                                .add(IB_NAME) // 5: name
                        )
                )
                .build();
        Files.writeString(staticTempDir.resolve("1CV8Clst.lst"), clstContent);

        // 1.2 Create 1Cv8.lgf
        MockLogFileGenerator.generateLgfFile(logFolderPath.resolve("1Cv8.lgf"));

        registry.add("onec.log.clickhouse.enabled", () -> "true");
        registry.add("onec.log.clickhouse.url", () -> getClickHouseJdbcUrlWithoutDatabase());
        registry.add("onec.log.clickhouse.username", () -> "default");
        registry.add("onec.log.clickhouse.password", () -> "test");

        // Setup clst folders
        registry.add("onec.log.clst-folders[0].folder", () -> staticTempDir.toString());
        registry.add("onec.log.clst-folders[0].templates[0].mask", () -> ".*");
        registry.add("onec.log.clst-folders[0].templates[0].template", () -> "[IBNAME]");
        
        // Exporter settings
        registry.add("onec.log.portion", () -> 100);
        registry.add("onec.log.reading-timeout", () -> 1);

        // Isolate config file to prevent cross-test interference
        registry.add("onec.log.server.config-file", () -> staticTempDir.resolve("config.json").toString());
    }

    @Test
    void testFullExportPipelineToClickHouse() throws Exception {
        // 1. Prepare .lgp file with events
        Path ibPath = staticTempDir.resolve(IB_DIR_NAME);
        Path logFolderPath = ibPath.resolve("1Cv8Log");
        Path lgpPath = logFolderPath.resolve("23010100.lgp");
        LogGenerator.createValidLog(lgpPath, 10);

        // 2. Wait for ExportersManager to pick up and export, verify data in ClickHouse
        String jdbcUrl = getClickHouseJdbcUrlWithoutDatabase() + "/" + IB_NAME + "?user=default&password=test";

        await().atMost(20, TimeUnit.SECONDS)
               .pollInterval(500, TimeUnit.MILLISECONDS)
               .untilAsserted(() -> {
                   try (Connection conn = DriverManager.getConnection(jdbcUrl);
                        Statement stmt = conn.createStatement();
                        ResultSet rs = stmt.executeQuery("SELECT count(*) FROM `" + IB_NAME + "`.EventLogItems")) {
                       Assertions.assertTrue(rs.next(), "No result from count query");
                       long count = rs.getLong(1);
                       Assertions.assertEquals(10, count, "Expected 10 items in ClickHouse");
                   }
               });
    }

    @AfterAll
    static void closeClickHousePools() {
        ClickHouseClient.closeAllPools();
    }
}