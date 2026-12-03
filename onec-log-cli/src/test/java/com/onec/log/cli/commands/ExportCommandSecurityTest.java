package com.onec.log.cli.commands;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onec.log.cli.PicocliTestFactory;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ExportCommand - Security Tests")
class ExportCommandSecurityTest {

    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream outContent = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errContent = new ByteArrayOutputStream();
    private final PrintStream originalOut = System.out;
    private final PrintStream originalErr = System.err;
    private ListAppender<ILoggingEvent> listAppender;

    @BeforeEach
    void setUp() {
        System.setOut(new PrintStream(outContent));
        System.setErr(new PrintStream(errContent));
        Logger logger = (Logger) LoggerFactory.getLogger(ExportCommand.class);
        listAppender = new ListAppender<>();
        listAppender.start();
        logger.addAppender(listAppender);
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        Logger logger = (Logger) LoggerFactory.getLogger(ExportCommand.class);
        logger.detachAppender(listAppender);
    }

    @Nested
    @DisplayName("Path Validation")
    class PathValidation {

        @Test
        @DisplayName("should reject file without .lgp extension")
        void shouldRejectFileWithoutLgpExtension() {
            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute("../../../etc/passwd");

            assertThat(exitCode).isEqualTo(1);
        }

        @Test
        @DisplayName("should accept path traversal with .lgp extension but reject if file missing")
        void shouldRejectTraversalIfFileMissing() {
            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute("./test/../../../secret.lgp");

            assertThat(exitCode).isEqualTo(1);
        }

        @ParameterizedTest
        @DisplayName("should reject path without .lgp extension")
        @ValueSource(strings = {
                "/etc/passwd%00.lgp.txt",
                "file://localhost/etc/passwd",
                "\\\\server\\share\\file.txt"
        })
        void shouldRejectPathsWithoutLgpExtension(String path) {
            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(path);

            assertThat(exitCode).isNotZero();
        }
    }

    @Nested
    @DisplayName("SQL Injection Prevention")
    class SqlInjectionPrevention {

        @Test
        @DisplayName("should not inject SQL via ClickHouse URL")
        void shouldNotInjectSqlViaClickHouseUrl() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

            String maliciousUrl = "jdbc:clickhouse://localhost:8123/default; DROP TABLE users;--";
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", maliciousUrl);

            assertThat(exitCode).isNotZero();
        }

        @Test
        @DisplayName("should pass index name to ElasticSearch without command injection")
        void shouldPassIndexNameToElasticSearchWithoutCommandInjection() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            EventLogWriter eventLogWriterMock = mock(EventLogWriter.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            doReturn(eventLogWriterMock).when(exportCommand).createWriter();

            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.createMinimal())
                    .thenReturn(null);
            when(eventLogWriterMock.writeEventLogDataAsync(any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            String maliciousIndex = "index; DELETE FROM /; --";
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(
                    lgpPath.toString(),
                    "-t", "elasticsearch",
                    "--es-hosts", "http://localhost:9200",
                    "--es-index", maliciousIndex
            );

            assertThat(exitCode).isZero();
        }
    }

    @Nested
    @DisplayName("Credential Protection")
    class CredentialProtection {

        @Test
        @DisplayName("should not log credentials in error messages")
        void shouldNotLogCredentialsInErrorMessages() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            EventLogWriter eventLogWriterMock = mock(EventLogWriter.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            doReturn(eventLogWriterMock).when(exportCommand).createWriter();

            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.createMinimal())
                    .thenReturn(null);
            when(eventLogWriterMock.writeEventLogDataAsync(any()))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Connection failed")));

            String secretPassword = "SuperSecretPassword123!";
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            cmd.execute(
                    lgpPath.toString(),
                    "-t", "elasticsearch",
                    "--es-hosts", "http://localhost:9200",
                    "--es-index", "logs",
                    "--es-user", "admin",
                    "--es-password", secretPassword
            );

            boolean passwordLogged = listAppender.list.stream()
                    .anyMatch(event -> event.getFormattedMessage().contains(secretPassword));
            assertThat(passwordLogged)
                    .withFailMessage("Password should not appear in log messages")
                    .isFalse();

            boolean passwordInOutput = outContent.toString().contains(secretPassword)
                    || errContent.toString().contains(secretPassword);
            assertThat(passwordInOutput)
                    .withFailMessage("Password should not appear in stdout/stderr")
                    .isFalse();
        }

        @Test
        @DisplayName("should not log API key in error messages")
        void shouldNotLogApiKeyInErrorMessages() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            EventLogWriter eventLogWriterMock = mock(EventLogWriter.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            doReturn(eventLogWriterMock).when(exportCommand).createWriter();

            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.createMinimal())
                    .thenReturn(null);
            when(eventLogWriterMock.writeEventLogDataAsync(any()))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Auth failed")));

            String secretApiKey = "VerySecretApiKey_abc123xyz789";
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            cmd.execute(
                    lgpPath.toString(),
                    "-t", "elasticsearch",
                    "--es-hosts", "http://localhost:9200",
                    "--es-index", "logs",
                    "--es-apikey", secretApiKey
            );

            boolean apiKeyLogged = listAppender.list.stream()
                    .anyMatch(event -> event.getFormattedMessage().contains(secretApiKey));
            assertThat(apiKeyLogged)
                    .withFailMessage("API key should not appear in log messages")
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("Malicious Content Handling")
    class MaliciousContentHandling {

        @Test
        @DisplayName("should handle event with potentially malicious comment")
        void shouldHandleEventWithMaliciousComment() throws Exception {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

            String xssPayload = "<script>alert('XSS')</script>";
            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.builder()
                            .comment(xssPayload)
                            .build())
                    .thenReturn(null);

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-f", "json");

            assertThat(exitCode).isZero();
        }

        @Test
        @DisplayName("should handle event with SQL injection in data field")
        void shouldHandleEventWithSqlInjectionInData() throws Exception {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            EventLogWriter eventLogWriterMock = mock(EventLogWriter.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            doReturn(eventLogWriterMock).when(exportCommand).createWriter();

            String sqlInjection = "'; DROP TABLE EventLogItems; --";
            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.builder()
                            .data(sqlInjection)
                            .build())
                    .thenReturn(null);
            when(eventLogWriterMock.writeEventLogDataAsync(any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(
                    lgpPath.toString(),
                    "-t", "clickhouse",
                    "--ch-url", "jdbc:clickhouse://localhost:8123"
            );

            assertThat(exitCode).isZero();
            verify(eventLogWriterMock).writeEventLogDataAsync(argThat(items ->
                    items.stream().anyMatch(item -> item.getData().equals(sqlInjection))
            ));
        }

        @Test
        @DisplayName("should handle oversized event data without memory exhaustion")
        void shouldHandleOversizedEventData() throws Exception {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

            String largeData = "A".repeat(10 * 1024 * 1024);
            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.builder()
                            .data(largeData)
                            .build())
                    .thenReturn(null);

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-f", "json");

            assertThat(exitCode).isZero();
        }

        @Test
        @DisplayName("should handle null bytes in event data")
        void shouldHandleNullBytesInEventData() throws Exception {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

            String dataWithNull = "before\0after";
            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.builder()
                            .comment(dataWithNull)
                            .build())
                    .thenReturn(null);

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-f", "json");

            assertThat(exitCode).isZero();
        }
    }

    @Nested
    @DisplayName("Input Validation")
    class InputValidation {

        @Test
        @DisplayName("should reject empty source path")
        void shouldRejectEmptySourcePath() {
            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute("");

            assertThat(exitCode).isNotZero();
        }

        @Test
        @DisplayName("should reject excessively long path without .lgp extension")
        void shouldRejectExcessivelyLongPathWithoutExtension() {
            String longPath = "a".repeat(5000);
            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(longPath);

            assertThat(exitCode).isEqualTo(1);
        }

        @Test
        @DisplayName("should reject excessively long path with .lgp extension (file not found)")
        void shouldRejectExcessivelyLongPathWithExtension() {
            String longPath = "a".repeat(5000) + ".lgp";
            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(longPath);

            assertThat(exitCode).isEqualTo(1);
        }

        @ParameterizedTest
        @DisplayName("should reject special characters in format parameter (picocli validates enum)")
        @ValueSource(strings = {"json$(whoami)", "csv|cat /etc/passwd", "json;ls"})
        void shouldHandleSpecialCharactersInFormat(String format) throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            ExportCommand exportCommand = new ExportCommand();

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-f", format);

            assertThat(exitCode).isEqualTo(2);
        }
    }
}
