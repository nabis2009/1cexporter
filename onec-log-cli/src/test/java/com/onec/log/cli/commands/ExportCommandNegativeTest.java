package com.onec.log.cli.commands;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onec.log.cli.PicocliTestFactory;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.core.exception.ReferenceResolutionException;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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
    private final ByteArrayOutputStream outContent = new ByteArrayOutputStream();
    private final PrintStream originalErr = System.err;
    private final PrintStream originalOut = System.out;
    private ListAppender<ILoggingEvent> listAppender;

    @BeforeEach
    void setUp() {
        System.setErr(new PrintStream(errContent));
        System.setOut(new PrintStream(outContent));
        Logger logger = (Logger) LoggerFactory.getLogger(ExportCommand.class);
        listAppender = new ListAppender<>();
        listAppender.start();
        logger.addAppender(listAppender);
    }

    @AfterEach
    void tearDown() {
        System.setErr(originalErr);
        System.setOut(originalOut);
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
            assertStderrContains("Source file does not exist");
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
            assertStderrContains("Global log format file (1Cv8.lgf) not found");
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
            assertLoggedContains("Error parsing log file");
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
            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenThrow(new LogParseException("Invalid event structure"));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString());

            assertThat(exitCode).isEqualTo(1);
            assertLoggedContains("Error parsing log file");
        }

        /** Red on develop: an unexpected error with exit code 2. */
        @Test
        @DisplayName("should fail with code 1 when the references cannot be resolved, writing to stdout")
        void shouldFailWithCode1OnReferenceResolutionFailureToStdout() throws IOException {
            ExportCommand exportCommand = commandFailingOnReferences();

            int exitCode = new CommandLine(exportCommand, new PicocliTestFactory())
                    .execute(tempDir.resolve("broken.lgp").toString());

            assertThat(exitCode).isEqualTo(1);
            assertReferenceFailureLoggedWithStackTrace();
        }

        /** Red on develop: wrapped as "Export to storage failed", as if the storage had broken. */
        @Test
        @DisplayName("should fail with code 1 when the references cannot be resolved, writing to storage")
        void shouldFailWithCode1OnReferenceResolutionFailureToStorage() throws IOException {
            ExportCommand exportCommand = commandFailingOnReferences();
            doReturn(mock(EventLogWriter.class)).when(exportCommand).createWriter();

            int exitCode = new CommandLine(exportCommand, new PicocliTestFactory())
                    .execute(tempDir.resolve("broken.lgp").toString(),
                            "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123");

            assertThat(exitCode).isEqualTo(1);
            assertReferenceFailureLoggedWithStackTrace();
        }

        /** A command whose reader fails to resolve the references of the first event (#147). */
        private ExportCommand commandFailingOnReferences() throws IOException {
            Files.createFile(tempDir.resolve("broken.lgp"));
            Files.createFile(tempDir.resolve("1Cv8.lgf"));
            LgpReader lgpReaderMock = mock(LgpReader.class);
            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenThrow(new ReferenceResolutionException("broken.lgp", 42L,
                            new LogParseException("I/O error while reading LGF file: 1Cv8.lgf")));
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(mock(LgfReader.class)).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            return exportCommand;
        }

        private void assertReferenceFailureLoggedWithStackTrace() {
            assertThat(listAppender.list)
                    .as("an ERROR naming the broken references, with the stack trace")
                    .anyMatch(event -> event.getFormattedMessage().startsWith(
                            "Error parsing log file: Resolving the references of the event at position 42")
                            && event.getThrowableProxy() != null);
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
            assertStderrContains(expectedMessage);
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

            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.createMinimal())
                    .thenReturn(null);
            when(eventLogWriterMock.writeEventLogDataAsync(any()))
                    .thenReturn(CompletableFuture.failedFuture(new TimeoutException("Connection timeout")));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123");

            assertThat(exitCode).isEqualTo(1);
            assertStderrContains("timed out");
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

            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
                    .thenReturn(TestDataGenerator.createMinimal())
                    .thenReturn(null);
            CompletableFuture<Void> failedFuture = new CompletableFuture<>();
            failedFuture.completeExceptionally(new CompletionException("Connection refused", new IOException()));
            when(eventLogWriterMock.writeEventLogDataAsync(any())).thenReturn(failedFuture);

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123");

            assertThat(exitCode).isEqualTo(1);
        }

        @Test
        @DisplayName("should return exit code 1 (not 2) when createWriter fails on storage initialization")
        void shouldReturnExitCode1WhenCreateWriterFails() throws Exception {
            Path lgpPath = tempDir.resolve("test.lgp");
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            Files.createFile(lgpPath);
            Files.createFile(lgfPath);

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            doThrow(new IllegalStateException("Failed to ensure database 'probe' exists"))
                    .when(exportCommand).createWriter();

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://127.0.0.1:1/probe");

            assertThat(exitCode).isEqualTo(1);
            assertStderrContains("Export to storage failed");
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
            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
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

            when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class)))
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

    @Nested
    @DisplayName("Secrets")
    class Secrets {

        /**
         * {@code --es-password} given bare with nothing to read from. picocli binds an empty string
         * (measured: with {@code System.in} at end-of-stream it prompts, reads EOF and continues with
         * {@code ""}), and before the guard the export went on to authenticate with an empty password.
         */
        @Test
        @DisplayName("secret option given without a value is rejected, not silently emptied")
        void secretGivenWithoutValueIsRejected() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Files.createFile(lgpPath);
            Files.createFile(tempDir.resolve("1Cv8.lgf"));
            InputStream originalIn = System.in;
            System.setIn(new ByteArrayInputStream(new byte[0]));
            try {
                ExportCommand exportCommand = new ExportCommand();
                CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());

                int exitCode = cmd.execute(lgpPath.toString(), "-t", "elasticsearch",
                        "--es-hosts", "http://localhost:9200", "--es-index", "idx", "--es-password");

                assertThat(exitCode).isEqualTo(1);
                assertStderrContains("--es-password was given without a value");
            } finally {
                System.setIn(originalIn);
            }
        }

        /**
         * A secret with {@code --target stdout} is refused outright. picocli prints the prompt for a
         * bare interactive option to stdout — the data channel — so the JSON stream would start with
         * "Enter value for --es-password: ". Nothing legitimate needs a credential to print to stdout.
         */
        @Test
        @DisplayName("secret option combined with --target stdout is refused")
        void secretWithStdoutTargetIsRefused() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Files.createFile(lgpPath);
            Files.createFile(tempDir.resolve("1Cv8.lgf"));

            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());

            int exitCode = cmd.execute(lgpPath.toString(), "--target", "stdout", "--es-password=s3cret");

            assertThat(exitCode).isEqualTo(1);
            assertStderrContains("--es-password cannot be combined with --target stdout");
        }

        /**
         * The guard matches on the bound value, not on the declared field type, so it keeps working
         * when the secrets move to {@code char[]}. Without this case that migration would disarm the
         * guard silently: every other test here goes through the {@code String} field.
         */
        @Test
        @DisplayName("empty secret is recognised in both String and char[] form")
        void emptySecretIsRecognisedInBothForms() {
            assertThat(ExportCommand.isEmptySecret("")).isTrue();
            assertThat(ExportCommand.isEmptySecret(new char[0])).isTrue();
            assertThat(ExportCommand.isEmptySecret("s3cret")).isFalse();
            assertThat(ExportCommand.isEmptySecret("s3cret".toCharArray())).isFalse();
            assertThat(ExportCommand.isEmptySecret(null)).isFalse();
        }

        /** The same option with a value must keep working — this is the batch path. */
        @Test
        @DisplayName("secret option with a value is accepted")
        void secretWithValueIsAccepted() throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            Files.createFile(lgpPath);
            Files.createFile(tempDir.resolve("1Cv8.lgf"));

            LgfReader lgfReaderMock = mock(LgfReader.class);
            LgpReader lgpReaderMock = mock(LgpReader.class);
            EventLogWriter writerMock = mock(EventLogWriter.class);
            ExportCommand exportCommand = spy(new ExportCommand());
            doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
            doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
            doReturn(writerMock).when(exportCommand).createWriter();
            when(writerMock.writeEventLogDataAsync(any())).thenReturn(CompletableFuture.completedFuture(null));

            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
            int exitCode = cmd.execute(lgpPath.toString(), "-t", "elasticsearch",
                    "--es-hosts", "http://localhost:9200", "--es-index", "idx",
                    "--es-password=secret");

            assertThat(exitCode).isZero();
            assertThat(errContent.toString(StandardCharsets.UTF_8)).doesNotContain("was given without a value");
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "--es-truststore-password",
                "--os-truststore-password",
                "--ls-truststore-password",
                "--loki-truststore-password",
                "--alloy-truststore-password",
                "--vl-truststore-password"
        })
        @DisplayName("every new truststore password option is marked interactive and refused with --target stdout (#156)")
        void truststorePasswordOptionsAreMarkedInteractiveAndRefusedWithStdout(String optionName) throws IOException {
            Path lgpPath = tempDir.resolve("test.lgp");
            if (!Files.exists(lgpPath)) {
                Files.createFile(lgpPath);
            }
            Path lgfPath = tempDir.resolve("1Cv8.lgf");
            if (!Files.exists(lgfPath)) {
                Files.createFile(lgfPath);
            }

            ExportCommand exportCommand = new ExportCommand();
            CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());

            int exitCode = cmd.execute(lgpPath.toString(), "--target", "stdout", optionName + "=s3cret");

            assertThat(exitCode).isEqualTo(1);
            assertStderrContains(optionName + " cannot be combined with --target stdout");
        }
    }

    /**
     * An operator-facing error must reach stderr and must never reach stdout.
     *
     * <p>This used to accept "on stderr <em>or</em> in the log", which passed on the version that sent
     * every message to both — and with the default console appender the copy went to stdout, the data
     * channel. An assertion that cannot fail on the code it is meant to guard is worse than none.
     */
    private void assertStderrContains(String message) {
        assertThat(errContent.toString(StandardCharsets.UTF_8))
                .as("operator error must be written to stderr")
                .contains(message);
        assertThat(outContent.toString(StandardCharsets.UTF_8))
                .as("stdout is the data channel and must stay clean")
                .doesNotContain(message);
    }

    /** For failures reported through the logger rather than through {@code printError}. */
    private void assertLoggedContains(String message) {
        assertThat(listAppender.list)
                .as("expected the logger to record: %s", message)
                .anyMatch(event -> event.getFormattedMessage().contains(message));
        assertThat(outContent.toString(StandardCharsets.UTF_8))
                .as("stdout is the data channel and must stay clean")
                .doesNotContain(message);
    }
}
