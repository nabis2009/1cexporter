package com.onec.log.parser;

import com.onec.log.converter.BracketsNodeToEventLogItemConverter;
import com.onec.log.converter.EventLogReferenceProvider;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.converter.ReferencedObject;
import com.onec.log.core.CancellationToken;
import com.onec.log.model.BracketsNode;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.LogGenerator;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end tests verifying the pipeline: LogGenerator -> BracketsParser -> BracketsNodeToEventLogItemConverter.
 *
 * <p>These tests ensure that generated log files can be correctly parsed and converted
 * into domain objects, covering the full parser-converter integration path.
 */
class ParserConverterTest {

    @TempDir
    Path tempDir;

    private EventLogReferenceProvider refProvider;
    private CancellationToken cancellationToken;
    private BracketsNodeToEventLogItemConverter converter;
    private final EventPresentationMapper presentationMapper = new EventPresentationMapper();

    @BeforeEach
    void setUp() {
        refProvider = mock(EventLogReferenceProvider.class);
        cancellationToken = mock(CancellationToken.class);

        when(refProvider.resolveUser(anyInt(), any(CancellationToken.class)))
                .thenReturn(new ReferencedObject("uuid1", "User1"));
        when(refProvider.resolveComputer(anyInt(), any(CancellationToken.class)))
                .thenReturn("Computer1");
        when(refProvider.resolveApplication(anyInt(), any(CancellationToken.class)))
                .thenReturn("App1");
        when(refProvider.resolveEvent(anyInt(), any(CancellationToken.class)))
                .thenReturn("Event1");
        when(refProvider.resolveMetadata(anyInt(), any(CancellationToken.class)))
                .thenReturn(new ReferencedObject("metaUuid", "Meta1"));
        when(refProvider.resolveServer(anyInt(), any(CancellationToken.class)))
                .thenReturn("Server1");
        when(refProvider.resolveMainPort(anyInt(), any(CancellationToken.class)))
                .thenReturn("1541");
        when(refProvider.resolveAddPort(anyInt(), any(CancellationToken.class)))
                .thenReturn("1540");

        converter = new BracketsNodeToEventLogItemConverter(
                refProvider, ZoneId.of("UTC"), LocalDateTime.MIN, presentationMapper
        );
    }

    @AfterEach
    void tearDown() {
        converter.close();
    }

    @Test
    void shouldParseAndConvertSingleEvent() throws Exception {
        Path logFile = tempDir.resolve("single.lgp");
        LogGenerator.createValidLog(logFile, 1);

        BracketsNode node = parseFirstEvent(logFile);

        var result = converter.convert(node, "test.lgp", 100, 200, cancellationToken);

        assertThat(result).isPresent();
        EventLogItem item = result.orElseThrow();
        assertThat(item.getComment()).isEqualTo("Event 0");
        assertThat(item.getUser()).isEqualTo("User1");
        assertThat(item.getUserUuid()).isEqualTo("uuid1");
        assertThat(item.getComputer()).isEqualTo("Computer1");
        assertThat(item.getServer()).isEqualTo("Server1");
        assertThat(item.getMetadata()).isEqualTo("Meta1");
        assertThat(item.getMetadataUuid()).isEqualTo("metaUuid");
        assertThat(item.getSeverity()).isEqualTo(Severity.INFORMATION);
        assertThat(item.getTransactionStatus()).isEqualTo(TransactionStatus.IN_PROCESS);
        assertThat(item.getFileName()).isEqualTo("test.lgp");
        assertThat(item.getEndPosition()).isEqualTo(100L);
        assertThat(item.getLgfEndPosition()).isEqualTo(200L);
        assertThat(item.getMainPort()).isEqualTo(1541);
        assertThat(item.getAddPort()).isEqualTo(1540);
        assertThat(item.getDateTime()).isNotNull();
    }

    @Test
    void shouldParseAndConvertMultipleEvents() throws Exception {
        int eventCount = 5;
        Path logFile = tempDir.resolve("batch.lgp");
        LogGenerator.createValidLog(logFile, eventCount);

        List<EventLogItem> items = parseAllEvents(logFile);

        assertThat(items).hasSize(eventCount);
        for (int i = 0; i < eventCount; i++) {
            assertThat(items.get(i).getComment()).isEqualTo("Event " + i);
            assertThat(items.get(i).getSeverity()).isEqualTo(Severity.INFORMATION);
        }
    }

    @Test
    void shouldParseAndConvertComplexLogWithSpecialCharacters() throws Exception {
        Path logFile = tempDir.resolve("complex.lgp");
        LogGenerator.createComplexLog(logFile);

        BracketsNode node = parseEventBlock(logFile);

        var result = converter.convert(node, "complex.lgp", 300, 400, cancellationToken);

        assertThat(result).isPresent();
        EventLogItem item = result.orElseThrow();
        assertThat(item.getComment()).contains("Multi");
        assertThat(item.getComment()).contains("quotes");
        assertThat(item.getFileName()).isEqualTo("complex.lgp");
    }

    @Test
    void shouldSkipEventsBeforeConfiguredDate() throws Exception {
        LocalDateTime baseDateTime = TestDataGenerator.DEFAULT_DATE_TIME;
        Path logFile = tempDir.resolve("skipbefore.lgp");
        LogGenerator.createValidLog(logFile, 1, baseDateTime);

        converter.close();
        converter = new BracketsNodeToEventLogItemConverter(
                refProvider, ZoneId.of("UTC"), baseDateTime.plusDays(1), presentationMapper
        );

        BracketsNode node = parseFirstEvent(logFile);

        var result = converter.convert(node, "test.lgp", 100, 200, cancellationToken);

        assertThat(result).isEmpty();
        assertThat(converter.getSkippedBeforeDate()).isEqualTo(1L);
    }

    @Test
    void shouldHandleCorruptedLogGracefully() throws Exception {
        Path logFile = tempDir.resolve("corrupted.lgp");
        LogGenerator.createCorruptedLog(logFile);

        String logContent = Files.readString(logFile);
        String[] lines = logContent.split("\n");
        String eventLine = lines[2].endsWith(",")
                ? lines[2].substring(0, lines[2].length() - 1)
                : lines[2];

        BracketsNode node = BracketsParser.parseBlock(eventLine);

        var result = converter.convert(node, "corrupted.lgp", 0, 0, cancellationToken);

        assertThat(result).isEmpty();
    }

    @Test
    void shouldPreserveEventOrderInBatch() throws Exception {
        int eventCount = 10;
        Path logFile = tempDir.resolve("order.lgp");
        LocalDateTime baseDateTime = LocalDateTime.of(2025, 6, 15, 12, 0, 0);
        LogGenerator.createValidLog(logFile, eventCount, baseDateTime);

        List<EventLogItem> items = parseAllEvents(logFile);

        assertThat(items).hasSize(eventCount);
        for (int i = 1; i < items.size(); i++) {
            assertThat(items.get(i).getDateTime())
                    .isAfterOrEqualTo(items.get(i - 1).getDateTime());
        }
    }

    private BracketsNode parseFirstEvent(Path logFile) throws Exception {
        String logContent = Files.readString(logFile);
        String[] lines = logContent.split("\n");
        String eventLine = lines[2];
        if (eventLine.endsWith(",")) {
            eventLine = eventLine.substring(0, eventLine.length() - 1);
        }
        return BracketsParser.parseBlock(eventLine);
    }

    /**
     * Extracts the last top-level bracket block from a log file.
     * Handles multiline content (e.g., comments with newlines) that split by lineSeparator cannot.
     */
    private BracketsNode parseEventBlock(Path logFile) throws Exception {
        String content = Files.readString(logFile);
        int guidEnd = content.indexOf("},") + 2;
        String afterGuid = content.substring(guidEnd).trim();
        if (afterGuid.endsWith(",")) {
            afterGuid = afterGuid.substring(0, afterGuid.length() - 1).trim();
        }
        return BracketsParser.parseBlock(afterGuid);
    }

    private List<EventLogItem> parseAllEvents(Path logFile) throws Exception {
        String logContent = Files.readString(logFile);
        String[] lines = logContent.split("\n");
        List<EventLogItem> items = new ArrayList<>();
        for (int i = 2; i < lines.length; i++) {
            String eventLine = lines[i].trim();
            if (eventLine.isEmpty()) {
                continue;
            }
            if (eventLine.endsWith(",")) {
                eventLine = eventLine.substring(0, eventLine.length() - 1);
            }
            BracketsNode node = BracketsParser.parseBlock(eventLine);
            converter.convert(node, "test.lgp", i * 100L, i * 200L, cancellationToken)
                    .ifPresent(items::add);
        }
        return items;
    }
}
