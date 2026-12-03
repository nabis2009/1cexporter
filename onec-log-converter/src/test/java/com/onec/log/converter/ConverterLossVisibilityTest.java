package com.onec.log.converter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.CancellationToken;
import com.onec.log.model.BracketsNode;
import com.onec.log.testkit.CapturedLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * An event the converter cannot turn into an item is lost: the reader moves past it and the cursor
 * follows. Each such path must therefore reach {@code onec_log_converter_failures_total}, which
 * {@code OnecLogConverterFailures} reads (#136), and leave a WARN naming the file and the position,
 * which is how the runbook finds the record in the {@code .lgp}.
 */
@DisplayName("Конвертер: потерянное событие видно в метрике и в журнале с позицией (#136)")
class ConverterLossVisibilityTest {

    private static final String FILE = "20261009000000.lgp";
    private static final long POSITION = 4242L;

    private final ConverterMetrics metrics = mock(ConverterMetrics.class);
    private final EventLogReferenceProvider referenceProvider = mock(EventLogReferenceProvider.class);
    private BracketsNodeToEventLogItemConverter converter;

    @BeforeEach
    void setUp() {
        converter = new BracketsNodeToEventLogItemConverter(referenceProvider, ZoneId.of("UTC"), null, null,
                5, new EventPresentationMapper(), metrics);
    }

    @AfterEach
    void tearDown() {
        converter.close();
    }

    @Test
    @DisplayName("Узел короче 17 полей — ошибка конвертации: метрика, счётчик и WARN с файлом и позицией")
    void aShortNodeIsCountedAsAFailureAndLoggedWithItsPosition() {
        BracketsNode node = new BracketsNode();
        for (int i = 0; i < 10; i++) {
            node.addNode(new BracketsNode("x"));
        }

        List<ILoggingEvent> warnings = convertCapturingWarnings(node);

        assertAll(
                () -> verify(metrics).recordConversionFailure(FILE),
                () -> assertEquals(1L, converter.getFailedConversions(), "failedConversions"),
                () -> assertEquals(1L, converter.getSkippedInsufficientFields(), "skippedInsufficientFields"),
                () -> assertEquals(List.of("Skipping malformed event in file '" + FILE + "' at position "
                        + POSITION + ": 10 fields, at least 17 expected"), CapturedLog.messages(warnings)));
        verifyNoInteractions(referenceProvider);
    }

    @Test
    @DisplayName("Битая дата — одна строка WARN с файлом, позицией и значением даты")
    void anInvalidDateIsLoggedOnceWithFileAndPosition() {
        List<ILoggingEvent> warnings = convertCapturingWarnings(TestDataFactory.fullLengthEvent("2026-10-09"));

        assertAll(
                () -> verify(metrics).recordConversionFailure(FILE),
                () -> assertEquals(1L, converter.getFailedConversions(), "failedConversions"),
                () -> assertEquals(List.of("Failed to convert event from file '" + FILE + "' at position "
                        + POSITION + ": invalid event date '2026-10-09'"), CapturedLog.messages(warnings)));
    }

    @Test
    @DisplayName("Пустая дата — одна строка WARN с файлом и позицией")
    void aMissingDateIsLoggedOnceWithFileAndPosition() {
        List<ILoggingEvent> warnings = convertCapturingWarnings(TestDataFactory.fullLengthEvent(null));

        assertAll(
                () -> verify(metrics).recordConversionFailure(FILE),
                () -> assertEquals(1L, converter.getFailedConversions(), "failedConversions"),
                () -> assertEquals(List.of("Failed to convert event from file '" + FILE + "' at position "
                        + POSITION + ": missing event date"), CapturedLog.messages(warnings)));
    }

    private List<ILoggingEvent> convertCapturingWarnings(BracketsNode node) {
        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            assertTrue(converter.convert(node, FILE, POSITION, 0L, CancellationToken.NONE).isEmpty(),
                    "событие, которое не сконвертировалось, не должно стать записью");
            return log.events(Level.WARN);
        }
    }
}
