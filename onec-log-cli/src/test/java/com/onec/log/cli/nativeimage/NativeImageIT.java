package com.onec.log.cli.nativeimage;

import com.onec.log.cli.commands.LogCliCommand;
import com.onec.log.cli.config.ConfigurationService;
import com.onec.log.cli.config.SmartDefaultProvider;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests designed to verify CLI functionality in GraalVM Native Image.
 *
 * <p>These tests avoid Mockito and reflection-heavy frameworks,
 * relying on real file I/O and picocli command execution instead.
 * When run with {@code mvn -Pnative test}, they are compiled into
 * a native binary and executed natively.
 *
 * <p>In JVM mode, they serve as additional integration tests.
 */
@DisplayName("Native Image CLI Integration Tests")
class NativeImageIT {

    @TempDir
    Path tempDir;

    private ByteArrayOutputStream outContent;
    private ByteArrayOutputStream errContent;

    @BeforeEach
    void setUp() {
        outContent = new ByteArrayOutputStream();
        errContent = new ByteArrayOutputStream();
    }

    @Test
    @DisplayName("--help should display usage information and exit with code 0")
    void helpOptionShouldDisplayUsage() {
        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("--help");

        assertThat(exitCode).isZero();
        String output = outContent.toString(StandardCharsets.UTF_8);
        assertThat(output).contains("onec-log-cli")
                .contains("export")
                .contains("status");
    }

    @Test
    @DisplayName("--version should display version string and exit with code 0")
    void versionOptionShouldDisplayVersion() {
        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("--version");

        assertThat(exitCode).isZero();
        String output = outContent.toString(StandardCharsets.UTF_8);
        assertThat(output).isNotBlank();
    }

    @Test
    @DisplayName("export --help should display export subcommand usage")
    void exportHelpShouldDisplaySubcommandUsage() {
        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("export", "--help");

        assertThat(exitCode).isZero();
        String output = outContent.toString(StandardCharsets.UTF_8);
        assertThat(output).contains("export")
                .contains("--format")
                .contains("--target")
                .contains(".lgp");
    }

    @Test
    @DisplayName("export should return error code 1 for nonexistent source file")
    void exportNonexistentFileShouldReturnError() {
        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("export", "/nonexistent/path/file.lgp");

        assertThat(exitCode).isEqualTo(1);
        assertThat(errContent.toString(StandardCharsets.UTF_8)).isNotBlank();
    }

    @Test
    @DisplayName("export should return error when lgf file is missing")
    void exportMissingLgfShouldReturnError() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);

        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("export", lgpPath.toString());

        assertThat(exitCode).isEqualTo(1);
        assertThat(errContent.toString(StandardCharsets.UTF_8)).isNotBlank();
    }

    @Test
    @DisplayName("export to stdout in JSON format should produce valid output")
    void exportJsonToStdoutShouldProduceOutput() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");

        MockLogFileGenerator.create()
                .withHeader(true)
                .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                        LocalDateTime.of(2024, 6, 15, 10, 30, 0),
                        "N", 1, 1, 1, 1, "I", "NativeImageTest"))
                .generate(lgpPath);

        MockLogFileGenerator.generateLgfFile(lgfPath);

        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("export", lgpPath.toString(), "--format", "json");

        assertThat(exitCode).isZero();
        String output = outContent.toString(StandardCharsets.UTF_8);
        assertThat(output).contains("NativeImageTest")
                .contains("dateTime");
    }

    @Test
    @DisplayName("export to stdout in CSV format should produce header and data rows")
    void exportCsvToStdoutShouldProduceOutput() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");

        MockLogFileGenerator.create()
                .withHeader(true)
                .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                        LocalDateTime.of(2024, 6, 15, 10, 30, 0),
                        "N", 1, 1, 1, 1, "I", "CsvNativeTest"))
                .generate(lgpPath);

        MockLogFileGenerator.generateLgfFile(lgfPath);

        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("export", lgpPath.toString(), "--format", "csv");

        assertThat(exitCode).isZero();
        String output = outContent.toString(StandardCharsets.UTF_8);
        assertThat(output).contains("DateTime,TransactionStatus")
                .contains("CsvNativeTest");
    }

    @Test
    @DisplayName("export with multiple events should produce output for each event")
    void exportMultipleEventsShouldProduceAllOutput() throws Exception {
        Path lgpPath = tempDir.resolve("multi.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");

        MockLogFileGenerator.create()
                .withHeader(true)
                .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                        LocalDateTime.of(2024, 1, 1, 0, 0, 0),
                        "N", 1, 1, 1, 1, "I", "Event1"))
                .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                        LocalDateTime.of(2024, 1, 1, 0, 0, 1),
                        "R", 1, 1, 1, 1, "W", "Event2"))
                .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                        LocalDateTime.of(2024, 1, 1, 0, 0, 2),
                        "N", 1, 1, 1, 1, "E", "Event3"))
                .generate(lgpPath);

        MockLogFileGenerator.generateLgfFile(lgfPath);

        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("export", lgpPath.toString(), "--format", "json");

        assertThat(exitCode).isZero();
        String output = outContent.toString(StandardCharsets.UTF_8);
        assertThat(output).contains("Event1")
                .contains("Event2")
                .contains("Event3");
    }

    @Test
    @DisplayName("export with unknown target should return error code 2 (usage error)")
    void exportUnknownTargetShouldReturnError() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");

        MockLogFileGenerator.create()
                .withHeader(true)
                .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                        LocalDateTime.of(2024, 1, 1, 0, 0, 0),
                        "N", 1, 1, 1, 1, "I", "Test"))
                .generate(lgpPath);

        MockLogFileGenerator.generateLgfFile(lgfPath);

        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("export", lgpPath.toString(), "--target", "unknown");

        assertThat(exitCode).isEqualTo(2);
        assertThat(errContent.toString(StandardCharsets.UTF_8)).isNotBlank();
    }

    @Test
    @DisplayName("status subcommand should return exit code 0")
    void statusCommandShouldSucceed() {
        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("status");

        assertThat(exitCode).isZero();
    }

    @Test
    @DisplayName("export with unsupported format should return error code 2 (usage error)")
    void exportUnsupportedFormatShouldReturnError() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");

        MockLogFileGenerator.create()
                .withHeader(true)
                .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                        LocalDateTime.of(2024, 1, 1, 0, 0, 0),
                        "N", 1, 1, 1, 1, "I", "Test"))
                .generate(lgpPath);

        MockLogFileGenerator.generateLgfFile(lgfPath);

        CommandLine cmd = createCommandLine();
        int exitCode = cmd.execute("export", lgpPath.toString(), "--format", "xml");

        assertThat(exitCode).isEqualTo(2);
        assertThat(errContent.toString(StandardCharsets.UTF_8)).isNotBlank();
    }

    private CommandLine createCommandLine() {
        LogCliCommand logCliCommand = new LogCliCommand();
        CommandLine cmd = new CommandLine(logCliCommand, new NativeTestFactory());
        cmd.setOut(new PrintWriter(outContent, true, StandardCharsets.UTF_8));
        cmd.setErr(new PrintWriter(errContent, true, StandardCharsets.UTF_8));
        return cmd;
    }

    /**
     * Lightweight factory for picocli that avoids Spring context and Mockito.
     * Suitable for native image testing where reflection is limited.
     */
    static final class NativeTestFactory implements CommandLine.IFactory {

        private final ConfigurationService configurationService = new ConfigurationService();

        @Override
        public <K> K create(Class<K> cls) throws Exception {
            if (cls == SmartDefaultProvider.class) {
                return cls.cast(new SmartDefaultProvider(configurationService));
            }
            return CommandLine.defaultFactory().create(cls);
        }
    }
}
