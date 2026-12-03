package com.onec.log.cli.commands;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.model.EventLogItem;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.cli.PicocliTestFactory;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.testkit.MockLogFileGenerator;
import com.onec.log.testkit.TestDataGenerator;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;

import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ExportCommandTest {

    @Spy
    @InjectMocks
    private ExportCommand exportCommand;

    @Mock
    private LgfReader lgfReaderMock;

    @Mock
    private LgpReader lgpReaderMock;

    private final ByteArrayOutputStream outContent = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errContent = new ByteArrayOutputStream();
    private final PrintStream originalOut = System.out;
    private final PrintStream originalErr = System.err;
    private ListAppender<ILoggingEvent> listAppender;

    @TempDir
    Path tempDir;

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
    void restoreStreams() {
        System.setOut(originalOut);
        System.setErr(originalErr);

        Logger logger = (Logger) LoggerFactory.getLogger(ExportCommand.class);
        logger.detachAppender(listAppender);
    }

    @Test
    void testSourceFileDoesNotExist() {
        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute("non_existent_file.lgp");

        assertThat(exitCode).isEqualTo(1);
        assertOperatorSees("Source file does not exist");
    }

    @Test
    void testLgfFileDoesNotExist() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString());

        assertThat(exitCode).isEqualTo(1);
        assertOperatorSees("Global log format file (1Cv8.lgf) not found");
    }

    @Test
    void testExportJson() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        EventLogItem item = TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2023, 1, 1, 12, 0, 0))
                .user("TestUser")
                .event("TestEvent")
                .build();

        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(item).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-f", "json");

        assertThat(exitCode).isZero();
        String output = outContent.toString();
        assertThat(output)
                .contains("\"user\":\"TestUser\"")
                .contains("\"event\":\"TestEvent\"")
                .contains("\"dateTime\":\"2023-01-01T12:00:00\"");
    }

    @Test
    void testExportCsv() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        EventLogItem item = TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2023, 1, 1, 12, 0, 0))
                .user("TestUser")
                .event("TestEvent,WithComma")
                .comment("Comment\nNewLine")
                .build();

        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(item).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-f", "csv");

        assertThat(exitCode).isZero();
        String output = outContent.toString();
        assertThat(output)
                .contains("DateTime,TransactionStatus")
                .contains("TestUser")
                .contains("\"TestEvent,WithComma\"")
                .contains("\"Comment\nNewLine\"");
    }

    @Test
    void testExportLog() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        EventLogItem item = TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 30, 45, 123_000_000))
                .severity(Severity.WARNING)
                .event("_$Data$_.Delete")
                .user("Иванов И.И.")
                .computer("WORKSTATION01")
                .application("BackgroundJob")
                .session(12345)
                .metadata("Документ.Заказ")
                .comment("Удаление документа")
                .data("line1\nline2")
                .build();

        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(item).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-f", "log");

        assertThat(exitCode).isZero();
        String output = outContent.toString();
        assertThat(output)
                .contains("[Предупреждение]")
                .contains("_$Data$_.Delete")
                .contains("user=\"Иванов И.И.\"")
                .contains("computer=\"WORKSTATION01\"")
                .contains("app=\"BackgroundJob\"")
                .contains("session=12345")
                .contains("metadata=\"Документ.Заказ\"")
                .contains("comment=\"Удаление документа\"")
                .contains("data=\"line1\\nline2\"")
                .contains("2024-01-15T10:30:45");
    }

    @Test
    void testExportLogEscapesQuotes() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        EventLogItem item = TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 30, 0))
                .severity(Severity.ERROR)
                .event("TestEvent")
                .comment("Value with \"quotes\" inside")
                .build();

        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(item).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-f", "log");

        assertThat(exitCode).isZero();
        String output = outContent.toString();
        assertThat(output).contains("comment=\"Value with \\\"quotes\\\" inside\"");
    }

    @Test
    void testExportLogEscapesBackslash() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        EventLogItem item = TestDataGenerator.builder()
                .dateTime(LocalDateTime.of(2024, 1, 15, 10, 30, 0))
                .severity(Severity.INFORMATION)
                .event("FileOperation")
                .data("C:\\Users\\test\\Documents\\file.txt")
                .comment("Path: D:\\Backup\\data")
                .build();

        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(item).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-f", "log");

        assertThat(exitCode).isZero();
        String output = outContent.toString();
        assertThat(output)
                .contains("data=\"C:\\\\Users\\\\test\\\\Documents\\\\file.txt\"")
                .contains("comment=\"Path: D:\\\\Backup\\\\data\"");
    }

    @Test
    void testExportLogWithNullFields() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        // Create EventLogItem with nullable fields set to null
        EventLogItem item = new EventLogItem(
                "test.lgp",                        // fileName
                0L,                                // endPosition
                0L,                                // lgfEndPosition
                1L,                                // id
                LocalDateTime.of(2025, 1, 1, 0, 0), // dateTime
                TransactionStatus.NONE,            // transactionStatus
                null,                              // transactionDateTime
                0L,                                // transactionNumber
                null,                              // userUuid
                "TestUser",                        // user
                null,                              // computer
                null,                              // application
                0L,                                // connection
                "TestEvent",                       // event
                Severity.INFORMATION,              // severity
                null,                              // comment
                null,                              // metadataUuid
                null,                              // metadata
                null,                              // data
                null,                              // dataPresentation
                null,                              // server
                0,                                 // mainPort
                0,                                 // addPort
                0L                                 // session
        );

        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(item).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-f", "log");

        assertThat(exitCode).isZero();
        String output = outContent.toString();
        assertThat(output)
                .contains("[Информация]")
                .contains("TestEvent")
                .contains("user=\"TestUser\"");
    }

    @Test
    void testExportToStorageThrowsExportCommandException() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
        EventLogWriter writerMock = mock(EventLogWriter.class);
        doReturn(writerMock).when(exportCommand).createWriter();

        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenThrow(new RuntimeException("Storage error"));

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123");

        assertThat(exitCode).isEqualTo(1);
        assertOperatorSees("Export to storage failed");
    }

    @Test
    void testExportToVictoriaLogsWithoutUrlFails() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-t", "victorialogs");

        assertThat(exitCode).isEqualTo(1);
        assertOperatorSees("--vl-url is required");
    }

    @Test
    void testExportToVictoriaLogsCallsCreateWriter() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.createFile(lgfPath);

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
        EventLogWriter writerMock = mock(EventLogWriter.class);
        doReturn(writerMock).when(exportCommand).createWriter();

        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-t", "victorialogs", "--vl-url", "http://localhost:9428");

        assertThat(exitCode).isZero();
        verify(exportCommand).createWriter();
    }

    @Test
    void testExportLogToJsonWithRealParser() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");

        MockLogFileGenerator.create()
            .withHeader(true)
            .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                LocalDateTime.now(), "R", 1, 1, 1, 1, "I", "Test Event Comment"))
            .generate(lgpPath);

        String lgfContent = """
            {"1","user-uuid-1","User1","1"},
            {"2","Computer1","1"},
            {"3","App1","1"},
            {"4","Event1","1"},
            {"5","meta-uuid-1","Metadata1","1"},
            {"6","Server1","1"},
            {"7","MainPort1","1"},
            {"8","AddPort1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        ExportCommand command = new ExportCommand();
        CommandLine cmd = new CommandLine(command, new PicocliTestFactory());

        int exitCode = cmd.execute(lgpPath.toString(), "-f", "json");

        assertThat(exitCode).isZero();

        String output = outContent.toString();
        assertThat(output)
                .contains("Test Event Comment")
                .contains("User1")
                .contains("user-uuid-1");
    }


    /**
     * Asserts that an operator-facing error reached stderr and stayed out of stdout.
     *
     * <p>This used to search "stderr plus the log" and assert on the concatenation, which passed
     * equally on the version where {@code printError} duplicated every message into the logger — and
     * the logger's default appender wrote to stdout, the data channel a caller pipes into {@code jq}.
     * All four call sites go through {@code printError}, so stderr alone is the right expectation.
     */
    private void assertOperatorSees(String message) {
        assertThat(errContent.toString(java.nio.charset.StandardCharsets.UTF_8))
                .as("operator error must reach stderr")
                .contains(message);
        assertThat(outContent.toString(java.nio.charset.StandardCharsets.UTF_8))
                .as("stdout is the data channel and must stay clean")
                .doesNotContain(message);
    }

    /**
     * Кольцо обёрток: {@code initCause} запрещает только прямую самоссылку, а кольцо из двух
     * {@code CompletionException} собирается штатно. Разворачивание обязано на нём закончиться, а не
     * повесить команду. Предел времени — чтобы зависание было падением теста.
     */
    @Test
    void unwrapCompletionException_endsOnARingOfWrappers() {
        // Подклассы — потому что конструкторы CompletionException защищённые, а причина одноаргументного
        // остаётся открытой для initCause().
        var first = new CompletionException("first") {};
        var second = new CompletionException("second") {};
        first.initCause(second);
        second.initCause(first);

        RuntimeException unwrapped = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> ExportCommand.unwrapCompletionException(first));

        assertThat(unwrapped).isInstanceOf(ExportCommandException.class).hasCause(first);
    }
}
