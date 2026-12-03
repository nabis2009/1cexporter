package com.onec.log.converter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.core.exception.ReferenceResolutionException;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import com.onec.log.model.EventLogItem;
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
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * An {@link Error} in conversion is not a malformed event: it goes on as itself, the session fails on
 * it, and the next one reads the event again (GitLab #140, ADR-0016). It is not counted as a conversion
 * failure, and it leaves one ERROR line naming the event, without the stack trace — the manager logs
 * that, with the failure.
 *
 * <p>Before #140 an {@code Error} from a reference resolution task was wrapped in a
 * {@link LogParseException}: {@code convert} logged a WARN with its message only, counted a failure and
 * returned an empty result, so the event was lost with the cursor past it. With another task hanging, it
 * waited for the resolution timeout instead and, past three restarts, made the event a poison record. One
 * thrown on the calling thread went on, but left no line naming the event.
 *
 * <p>Any other failure of the resolution is not a malformed event either: since #147 it goes on as a
 * {@link ReferenceResolutionException} with the event's file and position, the session fails on it, and the
 * next one reads the event again (ADR-0017). It too is not counted and leaves one ERROR line without the
 * stack trace. Before #147 a {@link LogParseException} from the provider was a WARN, any other exception an
 * ERROR with the stack trace, and both an empty result with a counted failure.
 */
class ConverterErrorTest {

    private static final String FILE = "20261012000000.lgp";
    private static final String DATE = "20261012120000";
    private static final long POSITION = 4242L;
    private static final String LINKAGE = "Could not initialize class com.example.Codec";
    /** The subject of the ERROR line on an {@code Error} of the conversion (#140). */
    private static final String CONVERTING = "Converting the event";
    /** The subject of the ERROR line on a failure of the reference resolution (#147). */
    private static final String RESOLVING = "Resolving the references of the event";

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

    /** Red on develop: the {@code Error} became a {@code LogParseException} and an empty result. */
    @Test
    @Timeout(30)
    @DisplayName("Error из задачи разрешения ссылок выходит из convert сам, без счёта, с одной строкой ERROR")
    void errorFromAResolutionTaskGoesOnAsItself() {
        var linkage = new NoClassDefFoundError(LINKAGE);
        when(referenceProvider.resolveUser(anyInt(), any())).thenThrow(linkage);

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            Error thrown = assertThrows(Error.class, this::convert);

            assertSame(linkage, thrown, "the Error itself, not a wrapper");
            assertOneErrorLineNamingTheEvent(log, CONVERTING, "NoClassDefFoundError", LINKAGE);
        }
        assertNotCounted();
    }

    /**
     * The calling thread's {@code Error} — here from the cache lookup that comes before any task — went on
     * before #140 too. Red on develop on the line: it left none.
     */
    @Test
    @Timeout(30)
    @DisplayName("Error на потоке вызова выходит из convert сам и тоже оставляет строку ERROR")
    void errorOnTheCallingThreadGoesOnWithTheSameLine() {
        var linkage = new NoClassDefFoundError(LINKAGE);
        when(referenceProvider.tryCachedUser(anyInt())).thenThrow(linkage);

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            Error thrown = assertThrows(Error.class, this::convert);

            assertSame(linkage, thrown);
            assertOneErrorLineNamingTheEvent(log, CONVERTING, "NoClassDefFoundError", LINKAGE);
        }
        assertNotCounted();
    }

    /** An {@code Error} without a message is still named in the line, by its class. Red on develop. */
    @Test
    @Timeout(30)
    @DisplayName("Error без сообщения назван в строке по классу")
    void errorWithoutAMessageIsNamedByItsClass() {
        var overflow = new StackOverflowError();
        when(referenceProvider.resolveUser(anyInt(), any())).thenThrow(overflow);

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            Error thrown = assertThrows(Error.class, this::convert);

            assertSame(overflow, thrown);
            assertOneErrorLineNamingTheEvent(log, CONVERTING, "StackOverflowError", null);
        }
        assertNotCounted();
    }

    /**
     * An {@code Error} of one task does not wait for the others: they see the cancellation, and a hanging one
     * cannot turn the {@code Error} into a resolution timeout. Red on develop: the wait ran to the timeout.
     */
    @Test
    @Timeout(30)
    @DisplayName("Error задачи обрывает ожидание остальных: зависшая соседняя видит отмену, таймаута нет")
    void errorOfOneTaskCutsTheWaitAndCancelsTheOthers() throws InterruptedException {
        var linkage = new NoClassDefFoundError(LINKAGE);
        when(referenceProvider.resolveUser(anyInt(), any())).thenThrow(linkage);
        var neighbourCancelled = new CountDownLatch(1);
        when(referenceProvider.resolveComputer(anyInt(), any()))
                .thenAnswer(invocation -> hangUntilCancelled(invocation.getArgument(1), neighbourCancelled));

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            Error thrown = assertThrows(Error.class, this::convert);

            assertSame(linkage, thrown, "the Error itself, not a resolution timeout");
            assertOneErrorLineNamingTheEvent(log, CONVERTING, "NoClassDefFoundError", LINKAGE);
        }
        assertTrue(neighbourCancelled.await(2, TimeUnit.SECONDS), "the hanging task sees the cancellation");
        verify(metrics, never()).recordReferenceTimeout(any());
        assertNotCounted();
    }

    /**
     * The boundary: only an {@code Error} cuts the wait. Any other failure of one task still waits for the
     * rest, and with another task hanging the event ends in a resolution timeout. Green on develop.
     */
    @Test
    @Timeout(30)
    @DisplayName("RuntimeException задачи ждёт остальные: при зависшей соседней — по-прежнему таймаут")
    void otherFailureOfOneTaskStillWaitsForTheOthers() throws InterruptedException {
        when(referenceProvider.resolveUser(anyInt(), any()))
                .thenThrow(new IllegalStateException("LgfReader is disposed"));
        var neighbourCancelled = new CountDownLatch(1);
        when(referenceProvider.resolveComputer(anyInt(), any()))
                .thenAnswer(invocation -> hangUntilCancelled(invocation.getArgument(1), neighbourCancelled));

        try (var timingOut = new BracketsNodeToEventLogItemConverter(referenceProvider, ZoneId.of("UTC"), null,
                null, 1, new EventPresentationMapper(), metrics)) {
            var timeout = assertThrows(ReferenceResolutionTimeoutException.class, () -> timingOut.convert(
                    TestDataFactory.fullLengthEvent(DATE), FILE, POSITION, 0L, CancellationToken.NONE));

            assertEquals(POSITION, timeout.getEndPosition());
        }
        assertTrue(neighbourCancelled.await(2, TimeUnit.SECONDS), "the timeout cancels the hanging task");
        verify(metrics).recordReferenceTimeout(FILE);
        verify(metrics, never()).recordConversionFailure(any());
    }

    /**
     * Red on develop: a {@link LogParseException} from the provider was a malformed event — an empty result, a
     * counted failure and a WARN; any other exception an unexpected one — the same, with an ERROR and the stack
     * trace.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("providerFailures")
    @Timeout(30)
    @DisplayName("Сбой провайдера — ReferenceResolutionException, одна строка ERROR, без счёта")
    void aProviderFailureFailsTheSession(String name, RuntimeException failure) {
        when(referenceProvider.resolveUser(anyInt(), any())).thenThrow(failure);

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            var thrown = assertThrows(ReferenceResolutionException.class, this::convert);

            assertNamesTheEvent(thrown, failure);
            assertOneErrorLineNamingTheEvent(log, RESOLVING, name, failure.getMessage());
        }
        assertNotCounted();
    }

    static Stream<Arguments> providerFailures() {
        return Stream.of(
                Arguments.of("LogParseException",
                        new LogParseException("Failed to read next node from LGF file: 1Cv8.lgf")),
                Arguments.of("IllegalStateException", new IllegalStateException("LgfReader is disposed")));
    }

    /** The provider's cache lookup, on the calling thread, is part of the resolution too. Red on develop. */
    @Test
    @Timeout(30)
    @DisplayName("Сбой синхронного пути (tryCachedXxx) — тоже ReferenceResolutionException")
    void failureOfACacheLookupFailsTheSessionToo() {
        var broken = new IllegalStateException("cache is closed");
        when(referenceProvider.tryCachedUser(anyInt())).thenThrow(broken);

        try (CapturedLog log = CapturedLog.of(BracketsNodeToEventLogItemConverter.class)) {
            var failure = assertThrows(ReferenceResolutionException.class, this::convert);

            assertNamesTheEvent(failure, broken);
            assertOneErrorLineNamingTheEvent(log, RESOLVING, "IllegalStateException", "cache is closed");
        }
        assertNotCounted();
    }

    /**
     * GitLab #150: если левая задача упала с RuntimeException, а правая — с Error, {@code allOf}
     * может завершиться исключением левой до того, как сработает колбэк {@code firstErrorOf}.
     * Выбор исхода обязан предпочесть Error среди завершённых задач.
     */
    @Test
    @DisplayName("При одновременном RuntimeException и Error выигрывает Error (#150)")
    void selectFailurePrefersTaskErrorOverSiblingException() {
        var siblingFailure = new IllegalStateException("LgfReader is disposed");
        var linkage = new NoClassDefFoundError("Could not initialize class com.example.Codec");
        var leftFuture = java.util.concurrent.CompletableFuture.<String>failedFuture(
                new java.util.concurrent.CompletionException(siblingFailure));
        var rightFuture = java.util.concurrent.CompletableFuture.<String>failedFuture(
                new java.util.concurrent.CompletionException(linkage));
        var okFuture = java.util.concurrent.CompletableFuture.completedFuture("ok");

        Throwable selected = BracketsNodeToEventLogItemConverter.selectFailure(
                new java.util.concurrent.ExecutionException(siblingFailure),
                List.of(leftFuture, okFuture, rightFuture));

        assertSame(linkage, selected, "Error соседней задачи не должен теряться за RuntimeException из allOf");
    }

    // --- helpers -------------------------------------------------------------------------------------

    private Optional<EventLogItem> convert() {
        return converter.convert(TestDataFactory.fullLengthEvent(DATE), FILE, POSITION, 0L,
                CancellationToken.NONE);
    }

    /**
     * One ERROR line, {@code subject} at the event's position and file "broke" with the failure, without the
     * stack trace — the manager logs that, with the failure — and no WARN: not a malformed event.
     */
    private static void assertOneErrorLineNamingTheEvent(CapturedLog log, String subject, String failureClass,
                                                         String failureMessage) {
        List<ILoggingEvent> errors = log.events(Level.ERROR);
        assertAll(
                () -> assertEquals(List.of(subject + " at position " + POSITION + " of file '" + FILE
                        + "' broke: " + failureClass + ": " + failureMessage
                        + "; the session fails and the event is read again"), CapturedLog.messages(errors)),
                () -> assertNull(errors.isEmpty() ? null : errors.getFirst().getThrowableProxy(),
                        "no stack trace here — the manager logs it with the failure"),
                () -> assertTrue(log.events(Level.WARN).isEmpty(),
                        "not a malformed event: " + CapturedLog.messages(log.events(Level.WARN))));
    }

    private static void assertNamesTheEvent(ReferenceResolutionException failure, Throwable cause) {
        assertAll(
                () -> assertSame(cause, failure.getCause(), "the failure itself is the cause"),
                () -> assertEquals(FILE, failure.getFileName()),
                () -> assertEquals(POSITION, failure.getEndPosition()));
    }

    private void assertNotCounted() {
        assertEquals(0L, converter.getFailedConversions(), "not a conversion failure");
        verify(metrics, never()).recordConversionFailure(any());
    }

    /** Hangs, as a read of a stuck {@code .lgf} would, until the token is cancelled, and reports that it was. */
    private static String hangUntilCancelled(CancellationToken token, CountDownLatch cancelled)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!token.isCancellationRequested() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        if (token.isCancellationRequested()) {
            cancelled.countDown();
        }
        return "";
    }
}
