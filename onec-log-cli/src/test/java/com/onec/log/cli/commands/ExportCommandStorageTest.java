package com.onec.log.cli.commands;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.cli.PicocliTestFactory;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import picocli.CommandLine;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ExportCommandStorageTest {

    @Spy
    @InjectMocks
    private ExportCommand exportCommand;

    @Mock
    private LgfReader lgfReaderMock;

    @Mock
    private LgpReader lgpReaderMock;

    @Mock
    private EventLogWriter eventLogWriterMock;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws IOException {
        Path lgpPath = tempDir.resolve("test.lgp");
        if (!Files.exists(lgpPath)) Files.createFile(lgpPath);
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        if (!Files.exists(lgfPath)) Files.createFile(lgfPath);
    }

    @Test
    void testExportToStorage_ClickHouse() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(eventLogWriterMock).when(exportCommand).createWriter();

        when(eventLogWriterMock.writeEventLogDataAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(TestDataGenerator.createMinimal()).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "--target", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123");

        assertEquals(0, exitCode);
        verify(eventLogWriterMock, times(1)).writeEventLogDataAsync(anyList());
        verify(eventLogWriterMock).close();
    }

    @Test
    void testExportToStorage_ElasticSearch() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(eventLogWriterMock).when(exportCommand).createWriter();

        when(eventLogWriterMock.writeEventLogDataAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(TestDataGenerator.createMinimal()).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "--target", "elasticsearch", "--es-hosts", "http://localhost:9200", "--es-index", "idx");

        assertEquals(0, exitCode);
        verify(eventLogWriterMock, times(1)).writeEventLogDataAsync(anyList());
        verify(eventLogWriterMock).close();
    }

    @Test
    void testExportToStorage_OpenSearch() throws Exception {
        Path lgpPath = tempDir.resolve("test.lgp");

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(eventLogWriterMock).when(exportCommand).createWriter();

        when(eventLogWriterMock.writeEventLogDataAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(TestDataGenerator.createMinimal()).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "--target", "opensearch", "--os-hosts", "https://localhost:9200", "--os-index", "idx");

        assertEquals(0, exitCode);
        verify(eventLogWriterMock, times(1)).writeEventLogDataAsync(anyList());
        verify(eventLogWriterMock).close();
    }

    @Test
    void testExportToStorage_OpenSearch_MissingHosts() {
        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        Path lgpPath = tempDir.resolve("test.lgp");

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "--target", "opensearch", "--os-index", "idx");

        assertEquals(1, exitCode);
    }

    @Test
    void testExportToStorage_OpenSearch_MissingIndex() {
        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        Path lgpPath = tempDir.resolve("test.lgp");

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "--target", "opensearch", "--os-hosts", "https://localhost:9200");

        assertEquals(1, exitCode);
    }

    @Test
    @DisplayName("should export to storage with custom write timeout")
    void testExportToStorage_WithCustomWriteTimeout() {
        Path lgpPath = tempDir.resolve("test.lgp");

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(eventLogWriterMock).when(exportCommand).createWriter();

        when(eventLogWriterMock.writeEventLogDataAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(lgpReaderMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(TestDataGenerator.createMinimal()).thenReturn(null);

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "--target", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123", "--write-timeout", "120");

        assertEquals(0, exitCode);
        verify(eventLogWriterMock, times(1)).writeEventLogDataAsync(anyList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "-999"})
    @DisplayName("should return error for invalid write timeout")
    void testExportToStorage_InvalidWriteTimeout(String timeout) {
        Path lgpPath = tempDir.resolve("test.lgp");

        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        StringWriter errWriter = new StringWriter();
        cmd.setErr(new PrintWriter(errWriter));
        int exitCode = cmd.execute(lgpPath.toString(), "--target", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123", "--write-timeout", timeout);

        assertEquals(1, exitCode);
        assertThat(errWriter.toString()).contains("--write-timeout");
    }

    @Test
    void testExportToStorage_MissingArgs() {
        // Test real createWriter logic (implicitly) by NOT mocking createWriter
        doReturn(lgfReaderMock).when(exportCommand).createLgfReader(anyString());
        doReturn(lgpReaderMock).when(exportCommand).createLgpReader(anyString(), any(LgfReader.class));

        Path lgpPath = tempDir.resolve("test.lgp");

        CommandLine cmd = new CommandLine(exportCommand, new PicocliTestFactory());
        // Missing --ch-url for clickhouse target
        int exitCode = cmd.execute(lgpPath.toString(), "--target", "clickhouse");

        assertEquals(1, exitCode);
    }
}
