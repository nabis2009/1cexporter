package com.onec.log.converter;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.PoisonPositions;
import com.onec.log.core.exception.ConversionInterruptedException;
import com.onec.log.core.exception.ReferenceResolutionException;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import com.onec.log.model.BracketsNode;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BracketsNodeToEventLogItemConverterTest {

    @Mock
    private EventLogReferenceProvider referenceProvider;

    @Mock
    private CancellationToken cancellationToken;

    private BracketsNodeToEventLogItemConverter converter;
    private final ZoneId zoneId = ZoneId.of("UTC");
    private final LocalDateTime skipBefore = LocalDateTime.MIN;
    private final EventPresentationMapper presentationMapper = new EventPresentationMapper();

    @BeforeEach
    void setUp() {
        converter = new BracketsNodeToEventLogItemConverter(referenceProvider, zoneId, skipBefore, presentationMapper);
    }

    @AfterEach
    void tearDown() {
        converter.close();
    }

    private BracketsNode createValueNode(String val) {
        return new BracketsNode(val);
    }

    private BracketsNode createEventNode() {
        return createEventNode("20250101120000", "Test Comment", "Data Pres", null);
    }

    private BracketsNode createEventNode(String dateTime, String comment, String dataPresentation, BracketsNode customData) {
        BracketsNode root = new BracketsNode();
        // 0: Date
        root.addNode(createValueNode(dateTime));
        // 1: Trans Status
        root.addNode(createValueNode("N"));
        // 2: Trans Data (Node)
        BracketsNode trans = new BracketsNode();
        trans.addNode(createValueNode("0")); // Trans date
        trans.addNode(createValueNode("0")); // Trans num
        root.addNode(trans);
        // 3: User (int)
        root.addNode(createValueNode("1"));
        // 4: Computer (int)
        root.addNode(createValueNode("2"));
        // 5: App (int)
        root.addNode(createValueNode("3"));
        // 6: Connection
        root.addNode(createValueNode("123"));
        // 7: Event (int)
        root.addNode(createValueNode("4"));
        // 8: Severity
        root.addNode(createValueNode("I"));
        // 9: Comment
        root.addNode(comment != null ? createValueNode(comment) : new BracketsNode((String) null));
        // 10: Metadata (int)
        root.addNode(createValueNode("5"));
        // 11: Data (Node) - complex
        if (customData != null) {
            root.addNode(customData);
        } else {
            BracketsNode dataNode = new BracketsNode();
            dataNode.addNode(createValueNode("S")); // Type String
            dataNode.addNode(createValueNode("Some Data"));
            root.addNode(dataNode);
        }
        // 12: Data Presentation
        root.addNode(dataPresentation != null ? createValueNode(dataPresentation) : new BracketsNode((String) null));
        // 13: Server (int)
        root.addNode(createValueNode("6"));
        // 14: Main Port (int)
        root.addNode(createValueNode("1540"));
        // 15: Add Port (int)
        root.addNode(createValueNode("1541"));
        // 16: Session
        root.addNode(createValueNode("456"));

        return root;
    }

    private void setupDefaultMocks() {
        when(referenceProvider.resolveUser(anyInt(), any())).thenReturn(new ReferencedObject("user-uuid", "User Name"));
        when(referenceProvider.resolveComputer(anyInt(), any())).thenReturn("Computer Name");
        when(referenceProvider.resolveApplication(anyInt(), any())).thenReturn("1CV8");
        when(referenceProvider.resolveEvent(anyInt(), any())).thenReturn("_$Session$_.Start");
        when(referenceProvider.resolveMetadata(anyInt(), any())).thenReturn(new ReferencedObject("meta-uuid", "Meta Name"));
        when(referenceProvider.resolveServer(anyInt(), any())).thenReturn("Server Name");
        when(referenceProvider.resolveMainPort(anyInt(), any())).thenReturn("1540");
        when(referenceProvider.resolveAddPort(anyInt(), any())).thenReturn("1541");
    }

    @Test
    void shouldConvertValidNode() {
        BracketsNode node = createEventNode();
        setupDefaultMocks();

        Optional<EventLogItem> result = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken);

        assertTrue(result.isPresent());
        EventLogItem item = result.orElseThrow();
        assertEquals(LocalDateTime.of(2025, 1, 1, 12, 0, 0), item.getDateTime());
        assertEquals(TransactionStatus.NONE, item.getTransactionStatus());
        assertEquals("test.lgp", item.getFileName());
        assertEquals(100L, item.getEndPosition());
        assertEquals(200L, item.getLgfEndPosition());
        assertEquals("user-uuid", item.getUserUuid());
        assertEquals("User Name", item.getUser());
        assertEquals("Computer Name", item.getComputer());
        assertEquals("Толстый клиент", item.getApplication());
        assertEquals("Сеанс.Начало", item.getEvent());
        assertEquals(Severity.INFORMATION, item.getSeverity());
        assertEquals("Test Comment", item.getComment());
        assertEquals("meta-uuid", item.getMetadataUuid());
        assertEquals("Meta Name", item.getMetadata());
        assertEquals("Some Data", item.getData());
        assertEquals("Data Pres", item.getDataPresentation());
        assertEquals("Server Name", item.getServer());
        assertEquals(123L, item.getConnection());
        assertEquals(1540, item.getMainPort());
        assertEquals(1541, item.getAddPort());
        assertEquals(456L, item.getSession());
        assertEquals(0L, item.getId());
    }

    @Test
    void shouldReturnEmptyIfBeforeSkipDate() {
        BracketsNode node = createEventNode();
        converter.close();
        converter = new BracketsNodeToEventLogItemConverter(referenceProvider, zoneId, LocalDateTime.of(2026, 1, 1, 0, 0), presentationMapper);

        Optional<EventLogItem> result = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken);

        assertTrue(result.isEmpty());
        assertEquals(1L, converter.getSkippedBeforeDate());
    }

    @Test
    void shouldReturnEmptyIfInsufficientFields() {
        BracketsNode node = new BracketsNode();
        for (int i = 0; i < 10; i++) {
            node.addNode(createValueNode("test"));
        }

        Optional<EventLogItem> result = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken);

        assertTrue(result.isEmpty());
        assertEquals(1L, converter.getSkippedInsufficientFields());
    }

    @Test
    void shouldHandleInvalidTransactionNumber() {
        BracketsNode root = new BracketsNode();
        root.addNode(createValueNode("20250101120000"));
        root.addNode(createValueNode("N"));
        BracketsNode trans = new BracketsNode();
        trans.addNode(createValueNode("0"));
        trans.addNode(createValueNode("INVALID_HEX")); // Invalid hex transaction number
        root.addNode(trans);
        root.addNode(createValueNode("1"));
        root.addNode(createValueNode("2"));
        root.addNode(createValueNode("3"));
        root.addNode(createValueNode("123"));
        root.addNode(createValueNode("4"));
        root.addNode(createValueNode("I"));
        root.addNode(createValueNode("Test Comment"));
        root.addNode(createValueNode("5"));
        BracketsNode dataNode = new BracketsNode();
        dataNode.addNode(createValueNode("S"));
        dataNode.addNode(createValueNode("Some Data"));
        root.addNode(dataNode);
        root.addNode(createValueNode("Data Pres"));
        root.addNode(createValueNode("6"));
        root.addNode(createValueNode("1540"));
        root.addNode(createValueNode("1541"));
        root.addNode(createValueNode("456"));
        setupDefaultMocks();

        Optional<EventLogItem> result = converter.convert(root, "test.lgp", 100L, 200L, cancellationToken);

        assertTrue(result.isPresent());
        assertEquals(0L, result.orElseThrow().getTransactionNumber());
    }

    @Test
    void shouldHandleInvalidMainPort() {
        BracketsNode node = createEventNode();
        setupDefaultMocks();
        when(referenceProvider.resolveMainPort(anyInt(), any())).thenReturn("NOT_A_NUMBER");

        Optional<EventLogItem> result = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken);

        assertTrue(result.isPresent());
        assertEquals(0, result.orElseThrow().getMainPort());
    }

    @Test
    void shouldHandleNullComment() {
        BracketsNode node = createEventNode("20250101120000", null, "Data Pres", null);
        setupDefaultMocks();

        EventLogItem result = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken).orElseThrow();

        assertEquals("", result.getComment());
    }

    @Test
    void shouldHandleNullDataPresentation() {
        BracketsNode node = createEventNode("20250101120000", "Test Comment", null, null);
        setupDefaultMocks();

        EventLogItem result = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken).orElseThrow();

        assertEquals("", result.getDataPresentation());
    }

    @Test
    void shouldHandleEmptyPortStrings() {
        BracketsNode node = createEventNode();
        setupDefaultMocks();
        when(referenceProvider.resolveMainPort(anyInt(), any())).thenReturn("");
        when(referenceProvider.resolveAddPort(anyInt(), any())).thenReturn("   ");

        EventLogItem item = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken).orElseThrow();

        assertEquals(0, item.getMainPort());
        assertEquals(0, item.getAddPort());
    }

    @Test
    void shouldHandleMaxRecursionDepthInData() {
        BracketsNode deeplyNestedData = createDeeplyNestedStructure(15);
        BracketsNode node = createEventNode("20250101120000", "Test Comment", "Data Pres", deeplyNestedData);
        setupDefaultMocks();

        EventLogItem item = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken).orElseThrow();

        assertTrue(item.getData().contains("[max depth exceeded]"));
    }

    @Test
    void shouldHandleMalformedTransactionData() {
        BracketsNode root = new BracketsNode();
        root.addNode(createValueNode("20250101120000"));
        root.addNode(createValueNode("N"));
        root.addNode(new BracketsNode()); // empty transaction data node
        root.addNode(createValueNode("1"));
        root.addNode(createValueNode("2"));
        root.addNode(createValueNode("3"));
        root.addNode(createValueNode("123"));
        root.addNode(createValueNode("4"));
        root.addNode(createValueNode("I"));
        root.addNode(createValueNode("Test Comment"));
        root.addNode(createValueNode("5"));
        BracketsNode dataNode = new BracketsNode();
        dataNode.addNode(createValueNode("S"));
        dataNode.addNode(createValueNode("Some Data"));
        root.addNode(dataNode);
        root.addNode(createValueNode("Data Pres"));
        root.addNode(createValueNode("6"));
        root.addNode(createValueNode("1540"));
        root.addNode(createValueNode("1541"));
        root.addNode(createValueNode("456"));
        setupDefaultMocks();

        EventLogItem item = converter.convert(root, "test.lgp", 100L, 200L, cancellationToken).orElseThrow();

        assertNull(item.getTransactionDateTime());
        assertEquals(0L, item.getTransactionNumber());
    }

    @Test
    void shouldReturnEmptyOnInvalidEventDate() {
        BracketsNode node = createEventNode("INVALID_DATE", "Test Comment", "Data Pres", null);

        Optional<EventLogItem> result = converter.convert(node, "test.lgp", 100L, 200L, cancellationToken);

        assertTrue(result.isEmpty());
        assertEquals(1L, converter.getFailedConversions());
    }

    @Test
    void shouldFailTheSessionOnReferenceProviderException() {
        BracketsNode node = createEventNode();
        when(referenceProvider.resolveUser(anyInt(), any()))
                .thenThrow(new RuntimeException("Provider failure"));

        // A broken provider is not a malformed event: the session fails and the event is read again (#147).
        var failure = assertThrows(ReferenceResolutionException.class,
                () -> converter.convert(node, "test.lgp", 100L, 200L, cancellationToken));

        assertEquals("Provider failure", failure.getCause().getMessage());
        assertEquals(0L, converter.getFailedConversions());
    }

    @Test
    void shouldRejectNonPositiveTimeout() {
        assertThrows(IllegalArgumentException.class, () ->
                new BracketsNodeToEventLogItemConverter(referenceProvider, zoneId, skipBefore, null, 0, presentationMapper, null));
        assertThrows(IllegalArgumentException.class, () ->
                new BracketsNodeToEventLogItemConverter(referenceProvider, zoneId, skipBefore, null, -1, presentationMapper, null));
    }

    @Test
    void shouldTrackConversionCounters() {
        assertEquals(0L, converter.getSkippedInsufficientFields());
        assertEquals(0L, converter.getSkippedBeforeDate());
        assertEquals(0L, converter.getFailedConversions());

        // Trigger insufficient fields — a broken record, so also a failed conversion (#136)
        converter.convert(new BracketsNode(), "test.lgp", 0L, 0L, cancellationToken);
        assertEquals(1L, converter.getSkippedInsufficientFields());
        assertEquals(1L, converter.getFailedConversions());

        // Trigger invalid date
        BracketsNode badDate = createEventNode("BAD", "Test Comment", "Data Pres", null);
        converter.convert(badDate, "test.lgp", 0L, 0L, cancellationToken);
        assertEquals(2L, converter.getFailedConversions());
    }

    private BracketsNode createDeeplyNestedStructure(int depth) {
        return TestDataFactory.createDeeplyNestedStructure(depth);
    }

    @Test
    void closeShouldNotShutdownExternalExecutor() {
        ExecutorService externalExecutor = Executors.newVirtualThreadPerTaskExecutor();
        var conv = new BracketsNodeToEventLogItemConverter(referenceProvider, zoneId, skipBefore, externalExecutor, 5, presentationMapper, null);

        conv.close();

        assertFalse(externalExecutor.isShutdown());
        externalExecutor.close();
    }

    @Test
    void closeShouldShutdownOwnedExecutor() {
        var conv = new BracketsNodeToEventLogItemConverter(referenceProvider, zoneId, skipBefore, presentationMapper);

        assertDoesNotThrow(conv::close);
    }

    @Test
    void closeIsIdempotent() {
        var conv = new BracketsNodeToEventLogItemConverter(referenceProvider, zoneId, skipBefore, presentationMapper);

        assertDoesNotThrow(() -> {
            conv.close();
            conv.close();
            conv.close();
        });
    }

    @Test
    void shouldThrowIfConvertCalledAfterClose() {
        converter.close();
        BracketsNode node = createEventNode();

        assertThrows(IllegalStateException.class,
                () -> converter.convert(node, "test.lgp", 100L, 200L, cancellationToken));
    }

    @Test
    void convert_whenReferenceResolutionTimesOut_throwsTimeoutExceptionNotEmpty() {
        // A resolution timeout must propagate (so the session restarts and re-reads the event),
        // NOT be swallowed into Optional.empty() which the reader would silently skip.
        ConverterMetrics metrics = mock(ConverterMetrics.class);
        when(referenceProvider.resolveUser(anyInt(), any())).thenAnswer(inv -> {
            Thread.sleep(2_000); // longer than the 1s timeout below
            return new ReferencedObject("u", "U");
        });

        try (var timingOut = new BracketsNodeToEventLogItemConverter(
                referenceProvider, zoneId, null, null, 1, presentationMapper, metrics)) {
            BracketsNode node = createEventNode();

            ReferenceResolutionTimeoutException ex = assertThrows(
                    ReferenceResolutionTimeoutException.class,
                    () -> timingOut.convert(node, "poison.lgp", 4242L, 0L, CancellationToken.NONE));

            assertEquals("poison.lgp", ex.getFileName());
            assertEquals(4242L, ex.getEndPosition());
            verify(metrics).recordReferenceTimeout("poison.lgp");
        }
    }

    /**
     * Red without the dedicated branch: {@code InterruptedException} was wrapped in a
     * {@code LogParseException}, {@code convert} treated it as a malformed event and returned an empty
     * result, and the reader skipped it — a permanent loss, because the cursor had already moved past
     * the event. The interrupt status was restored, which made the loss look handled.
     */
    @Test
    void convert_whenInterrupted_propagatesInsteadOfDroppingTheEvent() throws Exception {
        ConverterMetrics metrics = mock(ConverterMetrics.class);
        Thread caller = Thread.currentThread();
        when(referenceProvider.resolveUser(anyInt(), any())).thenAnswer(inv -> {
            caller.interrupt();
            Thread.sleep(5_000);        // interrupted immediately; the wait never completes
            return new ReferencedObject("u", "U");
        });

        boolean interruptedFlag;
        try (var converter = new BracketsNodeToEventLogItemConverter(
                referenceProvider, zoneId, null, null, 30, presentationMapper, metrics)) {
            BracketsNode node = createEventNode();

            try {
                assertThrows(ConversionInterruptedException.class,
                        () -> converter.convert(node, "file.lgp", 1000L, 0L, CancellationToken.NONE));
            } finally {
                // Clear unconditionally: this test interrupts its OWN thread, so a failed assertThrows
                // above would otherwise leak a raised flag into every subsequent test on this thread and
                // turn one readable failure into a cascade of unreproducible ones.
                interruptedFlag = Thread.interrupted();
            }

            assertTrue(interruptedFlag, "флаг прерывания должен быть восстановлен");
            assertEquals(0, converter.getFailedConversions(),
                    "прерывание — не сбой конвертации события");
            verify(metrics, never()).recordConversionFailure(any());
        }
    }

    @Test
    void convert_whenPositionIsPoison_skipsWithoutResolvingReferences() {
        ConverterMetrics metrics = mock(ConverterMetrics.class);
        PoisonPositions poison = (fileName, endPosition) ->
                "poison.lgp".equals(fileName) && endPosition == 4242L;

        try (var withPoison = new BracketsNodeToEventLogItemConverter(
                referenceProvider, zoneId, null, null, 5, presentationMapper, metrics, poison)) {
            BracketsNode node = createEventNode();

            Optional<EventLogItem> result =
                    withPoison.convert(node, "poison.lgp", 4242L, 0L, CancellationToken.NONE);

            assertTrue(result.isEmpty());
            verify(metrics).recordPoisonSkipped("poison.lgp");
            // The poison record is skipped before any reference resolution is attempted.
            verifyNoInteractions(referenceProvider);
        }
    }
}
