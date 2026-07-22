package com.onec.log.cli;

import com.onec.log.cli.commands.ExportCommand;
import com.onec.log.core.CancellationToken;
import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.parser.reader.LgpReaderConfig;
import com.onec.log.testkit.AbstractClickHouseE2ETest;
import com.onec.log.testkit.E2EUtils;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import picocli.CommandLine;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest
class E2EClickHouseTest extends AbstractClickHouseE2ETest {

    @Autowired
    private ExportCommand exportCommand;

    @Autowired
    private CommandLine.IFactory factory;

    @TempDir
    Path tempDir;

    @Test
    void shouldExportLogsToClickHouse() throws Exception {
        // 1. Generate sample logs
        Path lgpPath = tempDir.resolve("1Cv8.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        MockLogFileGenerator.generateLgfFile(lgfPath);
        MockLogFileGenerator.generateLgpFile(lgpPath, 100);

        // Verify reader
        try (LgfReader lgfReader = new LgfReader(lgfPath.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {
            assertNotNull(reader.readNextEventLogItem(CancellationToken.NONE), "Reader should find at least one item");
        }

        // 2. Run Export Command
        CommandLine cmd = new CommandLine(exportCommand, factory);
        int exitCode = cmd.execute(
                lgpPath.toString(),
                "--target", "clickhouse",
                "--ch-url", getClickHouseJdbcUrl() + "?user=default&password=test"
        );

        // 3. Verify exit code
        assertEquals(0, exitCode);

        // 4. Verify data in ClickHouse
        int count = E2EUtils.countClickHouseRows(getClickHouseJdbcUrl(), "default.EventLogItems", "default", "test");
        assertEquals(100, count);
    }

    @AfterAll
    static void closeClickHousePools() {
        ClickHouseClient.closeAllPools();
    }
}
