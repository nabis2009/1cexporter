package com.onec.log.converter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.ConversionCancelledException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.testkit.CapturedLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The caller cancelling while an event's references are being resolved gives no event, but a
 * {@link ConversionCancelledException}: the reader returns no event, and the next session reads it again
 * (GitLab #148). Not a malformed event and not a failure — nothing is counted, and nothing is logged above
 * DEBUG.
 *
 * <p>Before #148 the resolution tasks saw the cancellation, {@code LgfReader} left its read early and answered
 * with an empty value, and {@code convert} built the event from those answers: it went to storage with an
 * empty user, computer or metadata, and the cursor moved past it.
 *
 * <p>Cancellation wins over whatever the resolution ended with — a failure or a timeout — but not over an
 * {@link Error}.
 */
class ConverterCancellationTest {

    private static final String FILE = "20261012000000.lgp";
    private static final String DATE = "20261012120000";
    private static final long POSITION = 4242L;

    private final ConverterMetrics metrics = mock(ConverterMetrics.class);
    private final EventLogReferenceProvider referenceProvider = mock(EventLogReferenceProvider.class);
    private final AtomicBoolean stop = new AtomicBoolean();
    private final CountDownLatch resolving = new CountDownLatch(1);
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

    /** Red on develop: the event was built with an empty user. */
    @Test
    @Timeout(30)
    @DisplayName("Поставщик при отмене молча отдаёт пустое — события нет, ConversionCancelledException")
    void aProviderAnsweringEmptyOnCancellationGivesNoEvent() throws InterruptedException {
        when(referenceProvider.resolveUser(anyInt(), any())).thenAnswer(invocation -> {
            awaitCancellation(invocation.getArgument(1));
            // What LgfReader answers once readTill leaves its loop on the cancellation.
            return new ReferencedObject("", "");
        });

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            var cancelled = assertThrows(ConversionCancelledException.class, this::convertStoppedMidway);

            assertEquals("Resolving the references of the event at position " + POSITION + " of file '" + FILE
                    + "' was cancelled", cancelled.getMessage());
            assertNothingAboveDebug(log);
        }
        assertNotCounted();
    }

    /** Red on develop: the failure became an empty result, a counted failure and a WARN or an ERROR. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("failuresOnCancellation")
    @Timeout(30)
    @DisplayName("Сбой поставщика при отмене — тоже ConversionCancelledException, со сбоем в причине")
    void aFailureOnCancellationIsACancellation(String name, RuntimeException failure) throws InterruptedException {
        when(referenceProvider.resolveUser(anyInt(), any())).thenAnswer(invocation -> {
            awaitCancellation(invocation.getArgument(1));
            throw failure;
        });

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            var cancelled = assertThrows(ConversionCancelledException.class, this::convertStoppedMidway);

            assertSame(failure, cancelled.getCause(), "the failure it took the place of");
            assertNothingAboveDebug(log);
        }
        assertNotCounted();
    }

    static Stream<Arguments> failuresOnCancellation() {
        return Stream.of(
                Arguments.of("LogParseException", new LogParseException("Failed to read next node from LGF file")),
                Arguments.of("IllegalStateException", new IllegalStateException("LgfReader is disposed")));
    }

    /**
     * The provider's cache lookup, on the calling thread, is part of the resolution too: on a stop its failure
     * is a cancellation, not a broken reference that fails the session with an ERROR.
     */
    @Test
    @Timeout(30)
    @DisplayName("Сбой синхронного пути (tryCachedXxx) при отмене — тоже ConversionCancelledException")
    void aCacheLookupFailureOnCancellationIsACancellation() {
        var broken = new IllegalStateException("cache is closed");
        when(referenceProvider.tryCachedUser(anyInt())).thenThrow(broken);
        stop.set(true);

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            var cancelled = assertThrows(ConversionCancelledException.class, () -> converter.convert(
                    TestDataFactory.fullLengthEvent(DATE), FILE, POSITION, 0L, stop::get));

            assertSame(broken, cancelled.getCause(), "the failure it took the place of");
            assertNothingAboveDebug(log);
        }
        assertNotCounted();
    }

    /**
     * A task that ignores the cancellation keeps the wait going to the timeout. On a stop, that timeout is not
     * a resolution timeout: it would count towards a poison record for an event that only has to be read again.
     * Red on develop.
     */
    @Test
    @Timeout(30)
    @DisplayName("Отмена при зависшем поставщике — ConversionCancelledException, а не таймаут")
    void aCancellationWinsOverTheTimeout() throws InterruptedException {
        var released = new CountDownLatch(1);
        when(referenceProvider.resolveUser(anyInt(), any())).thenAnswer(_ -> {
            resolving.countDown();
            released.await(10, TimeUnit.SECONDS); // deaf to the token, as a stuck read would be
            return new ReferencedObject("", "");
        });

        try (var timingOut = new BracketsNodeToEventLogItemConverter(referenceProvider, ZoneId.of("UTC"), null,
                null, 1, new EventPresentationMapper(), metrics)) {
            Thread raiser = raiseTheStopOnceResolving();
            var cancelled = assertThrows(ConversionCancelledException.class, () -> timingOut.convert(
                    TestDataFactory.fullLengthEvent(DATE), FILE, POSITION, 0L, stop::get));
            raiser.join();

            assertInstanceOf(TimeoutException.class, cancelled.getCause(), "the timeout it took the place of");
            assertEquals(0L, timingOut.getFailedConversions(), "not a conversion failure");
        } finally {
            released.countDown();
        }
        verify(metrics, never()).recordReferenceTimeout(any());
        verify(metrics, never()).recordConversionFailure(any());
    }

    /** The boundary: an {@code Error} wins over the cancellation and goes on as itself (ADR-0016). */
    @Test
    @Timeout(30)
    @DisplayName("Error при поднятом токене остаётся Error")
    void anErrorWinsOverTheCancellation() throws InterruptedException {
        var linkage = new NoClassDefFoundError("Could not initialize class com.example.Codec");
        when(referenceProvider.resolveUser(anyInt(), any())).thenAnswer(invocation -> {
            awaitCancellation(invocation.getArgument(1));
            throw linkage;
        });

        Error thrown = assertThrows(Error.class, this::convertStoppedMidway);

        assertSame(linkage, thrown);
        assertNotCounted();
    }

    // --- helpers -------------------------------------------------------------------------------------

    /** Converts with the caller's token raised once a resolution task has started. */
    private void convertStoppedMidway() throws InterruptedException {
        Thread raiser = raiseTheStopOnceResolving();
        try {
            converter.convert(TestDataFactory.fullLengthEvent(DATE), FILE, POSITION, 0L, stop::get);
        } finally {
            raiser.join();
        }
    }

    private Thread raiseTheStopOnceResolving() {
        return Thread.ofVirtual().start(() -> {
            try {
                if (resolving.await(10, TimeUnit.SECONDS)) {
                    stop.set(true);
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Reports the task has started, then waits, as {@code LgfReader#readTill} does, until it sees the cancellation. */
    private void awaitCancellation(CancellationToken token) throws InterruptedException {
        resolving.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!token.isCancellationRequested() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(token.isCancellationRequested(), "the task must see the caller's cancellation");
    }

    private static void assertNothingAboveDebug(CapturedLog log) {
        assertAll(
                () -> assertTrue(log.events(Level.WARN).isEmpty(), "no WARN: " + messages(log.events(Level.WARN))),
                () -> assertTrue(log.events(Level.ERROR).isEmpty(), "no ERROR: " + messages(log.events(Level.ERROR))));
    }

    private void assertNotCounted() {
        assertEquals(0L, converter.getFailedConversions(), "not a conversion failure");
        verify(metrics, never()).recordConversionFailure(any());
    }

    private static List<String> messages(List<ILoggingEvent> events) {
        return events.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
