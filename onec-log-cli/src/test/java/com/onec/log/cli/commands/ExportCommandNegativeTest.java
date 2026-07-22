package com.onec.log.cli.commands;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onec.log.cli.PicocliTestFactory;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.LogParseException;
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ExportCommand - Negative Scenarios")
class ExportCommandNegativeTest {

    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream errContent = new ByteArrayOutputStream();
    private final PrintStream originalErr = System.err;
    private ListAppender<ILoggingEvent> listAppender;

    @BeforeEach
    void setUp() {
        System.setErr(new PrintStream(errContent));
        Logger logger = (Logger) LoggerFactory.getLogger(ExportCommand.class);
        listAppender = new ListAppender<>();
        listAppender.start();
        logger.addAppender(listAppender);
    }

    @AfterEach
    void tearDown() {
        System.setErr(originalErr);
        Logger logger = (Logger) LoggerFactory.getLogger(ExportCommand.class);
        logger.detachAppender(listAppender);
    }

    @Nested
    @DisplayName("File System Errors")
    class FileSystemErrors {

        @Test
        @DisplayName("should return error when source file does not exist")
        void shouldReturnErrorWhenSourceFileDoesNotExist() {
            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute("nonexistent_file.lgp");

            assertThat(exitCode).isEqualTo(1);
            assertLogContainsMessage("Source file does not exist");
        }

        @Test
        @DisplayName("should return error when lgf file is missing")
        void shouldReturnErrorWhenLgfFileMissing() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Files.createFile(lgpPath);

            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString());

            assertThat(exitCode).isEqualTo(1);
            assertLogContainsMessage("Global log format file (1Cv8.lgf) not found");
        }

        @Test
        @DisplayName("should return error when source path is a directory")
        void shouldReturnErrorWhenSourcePathIsDirectory() {
            Path dirPath = tempDir.resolve("subdir");

            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(dirPath.toString());

            assertThat(exitCode).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("Parse Errors")
    class ParseErrors {

        @Test
        @DisplayName("should handle corrupted lgp file gracefully")
        void shouldHandleCorruptedLgpFileGracefully() throws IOException {
            Path lgpPath = tempDir.resolve("corrupted.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doThrow(new LogParseException("Corrupted file structure"))
                    .when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString());

            assertThat(exitCode).isEqualTo(1);
            assertLogContainsMessage("Error parsing log file");
        }

        @Test
        @DisplayName("should handle invalid event data during parsing")
        void shouldHandleInvalidEventDataDuringParsing() throws IOException {
            Path lgpPath = tempDir.resolve("invalid.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            when(lgpReaderMock.readNextEventLogItem(CancellationToken.NONE))
                    .thenThrow(new LogParseException("Invalid event structure"));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString());

            assertThat(exitCode).isEqualTo(1);
            assertLogContainsMessage("Error parsing log file");
        }
    }

    @Nested
    @DisplayName("Storage Errors")
    class StorageErrors {

        static Stream<Arguments> invalidStorageConfigProvider() {
            return Stream.of(
                    Arguments.of(
                            "ClickHouse URL missing",
                            new String[]{"-t", "clickhouse"},
                            "--ch-url is required for ClickHouse export"),
                    Arguments.of(
                            "ElasticSearch hosts missing",
                            new String[]{"-t", "elasticsearch"},
                            "--es-hosts is required for ElasticSearch export"),
                    Arguments.of(
                            "ElasticSearch index missing",
                            new String[]{"-t", "elasticsearch", "--es-hosts", "http://localhost:9200"},
                            "--es-index is required for ElasticSearch export")
            );
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("invalidStorageConfigProvider")
        @DisplayName("should return error for invalid storage configuration")
        void shouldReturnErrorForInvalidStorageConfig(String scenario, String[] args, String expectedMessage)
                throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

            String[] fullArgs = new String[args.length + 1];
            fullArgs[0] = lgpPath.toString();
            System.arraycopy(args, 0, fullArgs, 1, args.length);

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(fullArgs);

            assertThat(exitCode).isEqualTo(1);
            assertLogContainsMessage(expectedMessage);
        }

        @Test
        @DisplayName("should return error for unknown target (picocli validates enum)")
        void shouldReturnErrorForUnknownTarget() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-t", "unknown-storage");

            assertThat(exitCode).isEqualTo(2);
        }

        @Test
        @DisplayName("should handle storage write timeout with descriptive message")
        void shouldHandleStorageWriteTimeout() throws Exception {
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

            when(lgpReaderMock.readNextEventLogItem(CancellationToken.NONE))
                    .thenReturn(TestDataGenerator.createMinimal())
                    .thenReturn(null);
            when(eventLogWriterMock.writeEventLogDataAsync(any()))
                    .thenReturn(CompletableFuture.failedFuture(new TimeoutException("Connection timeout")));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123");

            assertThat(exitCode).isEqualTo(1);
            assertLogContainsMessage("timed out");
        }

        @Test
        @DisplayName("should handle storage connection failure")
        void shouldHandleStorageConnectionFailure() throws Exception {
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

            when(lgpReaderMock.readNextEventLogItem(CancellationToken.NONE))
                    .thenReturn(TestDataGenerator.createMinimal())
                    .thenReturn(null);
            CompletableFuture<Void> failedFuture = new CompletableFuture<>();
            failedFuture.completeExceptionally(new CompletionException("Connection refused", new IOException()));
            when(eventLogWriterMock.writeEventLogDataAsync(any())).thenReturn(failedFuture);

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123");

            assertThat(exitCode).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("Format Errors")
    class FormatErrors {

        @Test
        @DisplayName("should return error for unsupported format (picocli validates enum)")
        void shouldReturnErrorForUnsupportedFormat() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            ExportCommand exportCommand = spy(new ExportCommand());

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-f", "xml");

            assertThat(exitCode).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("Resource Management")
    class ResourceManagement {

        @Test
        @DisplayName("should close readers on parse error")
        void shouldCloseReadersOnParseError() throws Exception {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            when(lgpReaderMock.readNextEventLogItem(CancellationToken.NONE))
                    .thenThrow(new LogParseException("Unexpected EOF"));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            cmd.execute(lgpPath.toString());

            verify(lgfReaderMock).close();
            verify(lgpReaderMock).close();
        }

        @Test
        @DisplayName("should close writer on storage error")
        void shouldCloseWriterOnStorageError() throws Exception {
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

            when(lgpReaderMock.readNextEventLogItem(CancellationToken.NONE))
                    .thenReturn(TestDataGenerator.createMinimal())
                    .thenReturn(null);
            when(eventLogWriterMock.writeEventLogDataAsync(any()))
                    .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Write failed")));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123");

            verify(lgfReaderMock).close();
            verify(lgpReaderMock).close();
            verify(eventLogWriterMock).close();
        }
    }

    private void assertLogContainsMessage(String message) {
        boolean found = listAppender.list.stream()
                .anyMatch(event -> event.getFormattedMessage().contains(message));
        assertThat(found).withFailMessage("Expected log message containing: %s", message).isTrue();
    }
}
