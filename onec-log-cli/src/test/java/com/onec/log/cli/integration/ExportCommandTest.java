package com.onec.log.cli.integration;

import com.onec.log.cli.commands.ExportCommand;
import com.onec.log.cli.PicocliTestFactory;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class ExportCommandTest {

    @TempDir
    Path tempDir;

    private ByteArrayOutputStream outContent;
    private ByteArrayOutputStream errContent;
    private final PrintStream originalOut = System.out;
    private final PrintStream originalErr = System.err;
    private ListAppender<ILoggingEvent> listAppender;

    @BeforeEach
    void setUp() {
        outContent = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outContent));
        errContent = new ByteArrayOutputStream();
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

    @Test
    void shouldExportLogToJson() throws Exception {
        // Arrange
        Path lgpPath = tempDir.resolve("test.lgp");
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        
        // Generate LGP with references pointing to index 1
        MockLogFileGenerator.create()
            .withHeader(true)
            .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                LocalDateTime.now(), "R", 1, 1, 1, 1, "I", "Test Event Comment"))
            .generate(lgpPath);
        
        // Create valid lgf file content - list of items, no outer braces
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

        // Act
        int exitCode = cmd.execute(lgpPath.toString(), "-f", "json");

        // Assert
        if (exitCode != 0) {
            originalOut.println("Test failed with exit code " + exitCode);
        }
        assertThat(exitCode).withFailMessage("Expected exit code 0, but was %d", exitCode).isZero();
        
        String output = outContent.toString();
        assertThat(output)
            .contains("Test Event Comment")
            .contains("User1")
            .contains("user-uuid-1");
    }
    
    @Test
    void shouldReturnErrorIfSourceMissing() {
        ExportCommand command = new ExportCommand();
        CommandLine cmd = new CommandLine(command, new PicocliTestFactory());
        
        int exitCode = cmd.execute("nonexistent.lgp");
        
        assertThat(exitCode).isEqualTo(1);
        // stderr only: accepting "stderr or log" would pass just as well on the version that sent the
        // message to both, and that copy went to stdout — the data channel.
        assertThat(errContent.toString(java.nio.charset.StandardCharsets.UTF_8)).contains("does not exist");
    }
}
