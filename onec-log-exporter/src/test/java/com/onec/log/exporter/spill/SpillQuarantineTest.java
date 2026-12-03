package com.onec.log.exporter.spill;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOpenException;
import com.onec.log.exporter.cursor.CursorWatermarkTracker;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;

/**
 * Quarantine of hopeless spill files (issue #112, ADR-0008).
 *
 * <p>The primary writer here rejects exactly one kind of batch — the hopeless one, recognised by its
 * size — and accepts everything else, which is the situation the relative count is meant to detect.
 * Fresh writes are simulated through {@link SpillReplayService#recordAcceptance()}, the call
 * {@link FallbackEventLogWriter} makes on every successful primary write.
 */
@DisplayName("Карантин безнадёжного батча")
class SpillQuarantineTest {

    private static final int HOPELESS_SIZE = 7;
    /** A second batch the storage rejects, of a different size so the two can be told apart in counts. */
    private static final int OTHER_HOPELESS_SIZE = 3;
    private static final String DESTINATION = "test";
    private static final String EXPORTER = "db1";
    private static final String QUALIFIER = "q1";

    @TempDir
    Path tempDir;

    private Path spillDir;
    private DiskSpillWriter spillWriter;
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;
    private AtomicReference<CircuitBreaker.State> storageState;
    private RejectingWriter primaryWriter;
    private final List<Long> confirmed = new ArrayList<>();
    private final AtomicInteger lost = new AtomicInteger();
    private SpillWatermarkCoordinator coordinator;

    @BeforeEach
    void setUp() {
        spillDir = tempDir.resolve("spill");
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
        spillWriter = new DiskSpillWriter(spillDir, 100, DESTINATION, metrics);
        storageState = new AtomicReference<>(CircuitBreaker.State.CLOSED);
        primaryWriter = new RejectingWriter();
        coordinator = new SpillWatermarkCoordinator((seq, position, lostEvents) -> {
            confirmed.add(seq);
            lost.addAndGet(lostEvents);
        }, lost::addAndGet);
        // As SpillStorageFactoryDecorator does: seeds the per-exporter counters at zero.
        metrics.registerSpillGauges(DESTINATION, EXPORTER, QUALIFIER, new ExportMetrics.SpillGaugeSources(
                spillWriter::getPendingFileCount, spillWriter::getPendingBytes, spillWriter::getTempFileBytes,
                spillWriter::getQuarantineFileCount, spillWriter::getQuarantineBytes, () -> 0));
    }

    @AfterEach
    void tearDown() {
        spillWriter.close();
    }

    private SpillReplayService service(int quarantineAfterFailures) {
        SpillReplayService service = new SpillReplayService(spillWriter, primaryWriter, storageState::get,
                DESTINATION, metrics, null,
                new SpillReplayService.Settings(3600, 72, true, quarantineAfterFailures, EXPORTER, QUALIFIER));
        service.setSpillWatermarkCoordinator(coordinator);
        return service;
    }

    /**
     * A service whose one-hour TTL ages out the files {@link #releasedFileTwoHoursOld} makes, with no
     * coordinator attached — as a session is before it gets that far.
     */
    private SpillReplayService serviceWithOneHourTtl() {
        return new SpillReplayService(spillWriter, primaryWriter, storageState::get, DESTINATION, metrics, null,
                new SpillReplayService.Settings(3600, 1, true, 1, EXPORTER, QUALIFIER));
    }

    /** A spilled batch, two hours old, whose move to quarantine released the cursor, placed in {@code dir}. */
    private Path releasedFileTwoHoursOld(Path dir) throws IOException {
        long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2);
        Path released = Files.createDirectories(dir).resolve("spill-" + old + "-1-released.jsonl");
        return Files.move(spillWriter.write(TestDataGenerator.generateBatch(HOPELESS_SIZE)), released);
    }

    /** Spills a batch and binds it to {@code seq}, as the exporter does for a SPILLED outcome. */
    private Path spillHeld(int size, long seq) throws IOException {
        Path file = spillWriter.write(TestDataGenerator.generateBatch(size));
        coordinator.register(file, seq, new EventLogPosition("a.lgp", 100 + seq, 0, seq), size);
        return file;
    }

    /**
     * The first tick that sees a file. Its failure is not counted: the file's baseline is the moment
     * the pass first saw it, and no fresh write came in between.
     */
    private static void firstLook(SpillReplayService service) {
        service.replayPending();
    }

    /** One replay tick preceded by a fresh write the storage accepted. */
    private static void tickWithFreshWrite(SpillReplayService service) {
        service.recordAcceptance();
        service.replayPending();
    }

    private double counter(String name) {
        var counter = registry.find(name).tag("exporter", EXPORTER).tag("qualifier", QUALIFIER).counter();
        return counter == null ? -1 : counter.count();
    }

    @Test
    @DisplayName("С порога засчитанных неудач файл уходит в карантин и отпускает курсор, не став потерей")
    void quarantinesAfterCountedFailuresAndReleasesCursor() throws IOException {
        Path hopeless = spillHeld(HOPELESS_SIZE, 0);

        try (SpillReplayService service = service(3)) {
            firstLook(service);
            tickWithFreshWrite(service);
            tickWithFreshWrite(service);
            assertTrue(Files.exists(hopeless), "two counted failures are below the threshold");
            assertTrue(confirmed.isEmpty(), "the cursor is still held");

            tickWithFreshWrite(service);
        }

        assertFalse(Files.exists(hopeless));
        assertTrue(Files.exists(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY)
                .resolve(hopeless.getFileName().toString().replace(".jsonl", "-released.jsonl"))),
                "marked released, timestamp kept: TTL keeps the original age");
        assertEquals(List.of(0L), confirmed, "quarantine confirms the held sequence");
        assertEquals(0, lost.get(), "a quarantined batch is not lost");
        assertEquals(0, coordinator.pendingCount());
        assertEquals(HOPELESS_SIZE, counter("onec.log.events.spill.quarantined"));
        assertEquals(4, counter("onec.log.spill.replay.failures"), "the first look plus three counted");
        assertEquals(0L, spillWriter.getPendingBytes(), "quarantine is outside the budget");
    }

    /**
     * A hopeless file fails every tick; a WARN per tick drowns the one line that says what to do.
     * WARN on the file's first failure and on its quarantine, DEBUG in between.
     */
    @Test
    @DisplayName("WARN — на первой неудаче файла и на переезде в карантин, повторы — DEBUG")
    void warnsOnFirstFailureAndQuarantineOnly() throws IOException {
        Logger logger = mock(Logger.class);
        spillHeld(HOPELESS_SIZE, 0);

        try (SpillReplayService service = new SpillReplayService(spillWriter, primaryWriter, storageState::get,
                DESTINATION, metrics, logger,
                new SpillReplayService.Settings(3600, 72, true, 3, EXPORTER, QUALIFIER))) {
            service.setSpillWatermarkCoordinator(coordinator);
            firstLook(service);
            for (int i = 0; i < 3; i++) {
                tickWithFreshWrite(service);
            }
        }

        assertEquals(1, warnings(logger, "Failed to replay spill file"), "only the first of four failures");
        assertEquals(1, warnings(logger, "Quarantined spill file"));
    }

    private static long warnings(Logger logger, String prefix) {
        return mockingDetails(logger).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("warn"))
                .filter(invocation -> invocation.getArgument(0) instanceof String format
                        && format.startsWith(prefix))
                .count();
    }

    /**
     * The sick-storage case an absolute count gets wrong: an expired Loki token is a 4xx that
     * the circuit breaker does not count, so the breaker stays CLOSED and replay fails every tick.
     * Nothing is accepted meanwhile, so nothing is counted.
     */
    @Test
    @DisplayName("Неудачи, пока хранилище не принимает ничего, не засчитываются")
    void failuresWhileNothingIsAcceptedAreNotCounted() throws IOException {
        primaryWriter.rejectEverything = true;
        Path file = spillHeld(5, 0);

        try (SpillReplayService service = service(3)) {
            for (int i = 0; i < 10; i++) {
                service.replayPending();
            }
        }

        assertTrue(Files.exists(file), "a recoverable batch must stay in the buffer");
        assertTrue(confirmed.isEmpty());
        assertEquals(10, counter("onec.log.spill.replay.failures"), "failures are still visible");
        assertEquals(0, counter("onec.log.events.spill.quarantined"));
    }

    /**
     * A call the breaker does not let through never reaches the storage, so it says nothing about the
     * batch. In HALF_OPEN fresh writes can take every probe permit and be accepted while replay's call
     * is refused — counting that would send a recoverable file to quarantine. The pass stops as if it
     * had found the breaker OPEN, and the file keeps its place.
     */
    @Test
    @DisplayName("Вызов, который не пропустил circuit breaker, файлу не засчитывается и места его не меняет")
    void callTheBreakerDoesNotLetThroughIsNoFailureOfTheFile() throws IOException {
        Path first = spillHeld(5, 0);
        Path second = spillHeld(4, 1);

        try (SpillReplayService service = service(1)) {
            primaryWriter.breakerRefuses = true;
            firstLook(service);
            for (int i = 0; i < 3; i++) {
                tickWithFreshWrite(service);
            }
            primaryWriter.breakerRefuses = false;
            service.replayPending();
        }

        assertTrue(spillWriter.listQuarantineFiles().isEmpty(), "the storage never saw the batch");
        assertFalse(Files.exists(first));
        assertFalse(Files.exists(second));
        assertEquals(List.of(5, 5, 5, 5, 5, 4), primaryWriter.attempts, "the first file keeps its place");
        assertEquals(0, counter("onec.log.spill.replay.failures"), "no replay was made");
        assertEquals(List.of(0L, 1L), confirmed);
    }

    @Test
    @DisplayName("Удачный replay другого файла тоже засчитывает неудачу — без свежих записей")
    void replayOfAnotherFileCountsAsAcceptance() throws IOException {
        Path hopeless = spillHeld(HOPELESS_SIZE, 0);
        spillHeld(5, 1);

        try (SpillReplayService service = service(1)) {
            // Tick 1: the older hopeless file goes first, fails with nothing accepted yet, and stops
            // the pass.
            service.replayPending();
            assertTrue(Files.exists(hopeless));
            // Tick 2, no fresh write: the other file now goes first, and its replay is what makes the
            // hopeless file's failure right after it count.
            service.replayPending();
        }

        assertFalse(Files.exists(hopeless));
        assertEquals(List.of(1L, 0L), confirmed);
    }

    /**
     * A stream of new hopeless batches, one per pass, while fresh writes go through. If a file that
     * never failed went first, every pass would stop on the newest hopeless file: the recoverable one
     * would never be tried again, and the cursor it holds — with the tracker's pending count behind
     * it — would grow without bound. New files go last.
     */
    @Test
    @DisplayName("Поток новых безнадёжных файлов не держит упавший раньше восстановимый")
    void streamOfNewHopelessFilesDoesNotHoldEarlierRecoverableFile() throws IOException {
        Path recoverable = spillHeld(5, 0);

        try (SpillReplayService service = service(3)) {
            primaryWriter.rejectEverything = true;
            firstLook(service);                        // the recoverable file fails during an outage
            primaryWriter.rejectEverything = false;
            for (int pass = 1; pass <= 5; pass++) {
                spillHeld(HOPELESS_SIZE, pass);        // a new hopeless batch every pass
                tickWithFreshWrite(service);
            }
        }

        assertFalse(Files.exists(recoverable), "the recoverable file must get its turn");
        assertTrue(confirmed.contains(0L));
    }

    /**
     * Idle exporter, the breaker waiting in OPEN: a hopeless file failed during the outage, so none of
     * its failures counts, while a recoverable one carries a counted failure from earlier. If files with
     * counted failures went last in HALF_OPEN, the hopeless file would take every probe and send the
     * breaker back to OPEN, and the recoverable one would wait for its TTL. In the one replay order the
     * probe goes to the file that has waited longest. The writer plays the breaker.
     */
    @Test
    @DisplayName("В HALF_OPEN безнадёжный файл без засчитанных неудач не забирает каждый пробный вызов")
    void halfOpenProbeDoesNotStickToHopelessFileWithUncountedFailures() throws IOException {
        Path recoverable = spillHeld(5, 0);

        try (SpillReplayService service = service(3)) {
            primaryWriter.rejectEverything = true;
            firstLook(service);                        // the recoverable file fails, uncounted
            tickWithFreshWrite(service);               // fails again while fresh writes go through: counted
            spillHeld(HOPELESS_SIZE, 1);
            service.replayPending();                   // the recoverable file fails once more
            service.replayPending();                   // the hopeless file fails, uncounted: nothing accepted
            primaryWriter.rejectEverything = false;
            primaryWriter.probeState = storageState;
            for (int wait = 0; wait < 2; wait++) {
                storageState.set(CircuitBreaker.State.HALF_OPEN);    // the breaker's wait is over
                service.replayPending();               // no fresh writes: the exporter is idle
            }
        }

        assertFalse(Files.exists(recoverable), "the probe must reach the recoverable file");
    }

    @Test
    @DisplayName("В HALF_OPEN файл без засчитанных неудач пробуется, даже если падал без чужого успеха")
    void halfOpenTriesFileWithOnlyUncountedFailures() throws IOException {
        primaryWriter.rejectEverything = true;
        spillHeld(5, 0);

        try (SpillReplayService service = service(3)) {
            service.replayPending();
            primaryWriter.rejectEverything = false;
            storageState.set(CircuitBreaker.State.HALF_OPEN);
            service.replayPending();
        }

        assertEquals(List.of(0L), confirmed);
    }

    @Test
    @DisplayName("0 выключает карантин: безнадёжный файл остаётся и держит курсор")
    void zeroDisablesQuarantine() throws IOException {
        Path hopeless = spillHeld(HOPELESS_SIZE, 0);

        try (SpillReplayService service = service(0)) {
            for (int i = 0; i < 10; i++) {
                tickWithFreshWrite(service);
            }
        }

        assertTrue(Files.exists(hopeless));
        assertTrue(confirmed.isEmpty());
    }

    /**
     * A file left by a previous session is not held by this one: its events are re-read from the
     * journal and spilled again as a new copy. Quarantining both is right — counting both would count
     * one batch twice (ADR-0008).
     */
    @Test
    @DisplayName("Файл прошлой сессии уходит в карантин, но в счётчик событий не идёт")
    void foreignFileIsQuarantinedButNotCounted() throws IOException {
        Path foreign = spillWriter.write(TestDataGenerator.generateBatch(HOPELESS_SIZE));

        try (SpillReplayService service = service(1)) {
            firstLook(service);
            tickWithFreshWrite(service);
        }

        assertFalse(Files.exists(foreign));
        assertEquals(1, spillWriter.getQuarantineFileCount(), "the file gauge counts what is on disk");
        assertFalse(DiskSpillWriter.isReleased(spillWriter.listQuarantineFiles().getFirst()),
                "no cursor of this session was released");
        assertEquals(0, counter("onec.log.events.spill.quarantined"));
        assertTrue(confirmed.isEmpty(), "nothing of this session was held");
    }

    /**
     * A released batch's quarantined copy is the only one once the cursor is saved past it, so its TTL
     * deletion is a loss — in whichever session TTL comes, usually a later one. A file left
     * by a previous session is a duplicate of events re-read and spilled again, and is not charged.
     */
    @Test
    @DisplayName("TTL карантина в следующей сессии: отпустивший курсор файл — потеря, файл прошлой сессии — нет")
    void quarantineTtlInLaterSessionChargesOnlyReleasedFiles() throws IOException {
        long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2);
        Path own = spillAged(old, 1, HOPELESS_SIZE);
        coordinator.register(own, 0, new EventLogPosition("a.lgp", 100, 0, 0), HOPELESS_SIZE);
        spillAged(old, 2, OTHER_HOPELESS_SIZE);

        // Session 1 quarantines both, with TTL out of the way.
        try (SpillReplayService session1 = service(1)) {
            firstLook(session1);
            for (int i = 0; i < 4 && spillWriter.getQuarantineFileCount() < 2; i++) {
                tickWithFreshWrite(session1);
            }
        }
        assertEquals(2, spillWriter.getQuarantineFileCount());
        assertEquals(0, lost.get(), "quarantine is not a loss");

        // Session 2 — a new coordinator that remembers nothing — lets the 1 h TTL age them out. The
        // coordinator's loss callback is EventLogExporter#recordLostItems in production.
        AtomicInteger lostInSession2 = new AtomicInteger();
        SpillReplayService session2 = serviceWithOneHourTtl();
        try (session2) {
            // The first pass runs before the session attaches its coordinator: the released file must
            // wait for one, the unmarked one may go.
            session2.replayPending();
            assertEquals(1, spillWriter.getQuarantineFileCount());
            assertTrue(DiskSpillWriter.isReleased(spillWriter.listQuarantineFiles().getFirst()));
            session2.setSpillWatermarkCoordinator(
                    new SpillWatermarkCoordinator((seq, position, lostEvents) -> { }, lostInSession2::addAndGet));
            session2.replayPending();
        }

        assertEquals(0, spillWriter.getQuarantineFileCount());
        assertEquals(HOPELESS_SIZE, lostInSession2.get(),
                "only the file whose quarantine released a cursor is a loss");
    }

    /** Spill file with a timestamp in the past, as TTL reads the age from the name. */
    private Path spillAged(long timestampMillis, long seq, int size) throws IOException {
        Path written = spillWriter.write(TestDataGenerator.generateBatch(size));
        Path aged = written.resolveSibling("spill-" + timestampMillis + "-" + seq + ".jsonl");
        Files.move(written, aged);
        return aged;
    }

    /**
     * The tracker's reorder buffer grows while a spilled batch holds the cursor; quarantine is what
     * bounds it (ADR-0008, no separate cap).
     */
    @Test
    @DisplayName("После карантина pending трекера курсора сходится к нулю")
    void cursorPendingConvergesAfterQuarantine() throws IOException {
        CursorWatermarkTracker tracker = new CursorWatermarkTracker(null);
        coordinator = new SpillWatermarkCoordinator((seq, position, lostEvents) -> tracker.confirm(seq, position, lostEvents),
                lost::addAndGet);
        Path hopeless = spillWriter.write(TestDataGenerator.generateBatch(HOPELESS_SIZE));
        coordinator.register(hopeless, 0, new EventLogPosition("a.lgp", 100, 0, 0), HOPELESS_SIZE);
        for (long seq = 1; seq <= 50; seq++) {
            tracker.confirm(seq, new EventLogPosition("a.lgp", 100 + seq, 0, seq), 0);
        }
        assertEquals(50, tracker.pendingCount());

        try (SpillReplayService service = service(1)) {
            firstLook(service);
            tickWithFreshWrite(service);
        }

        assertEquals(0, tracker.pendingCount());
        assertEquals(150L, tracker.currentWatermark().getEndPosition());
    }

    @Test
    @DisplayName("Возраст удерживаемого батча виден, после карантина — ноль")
    void oldestHeldAgeIsReportedUntilQuarantine() throws IOException {
        AtomicLong clock = new AtomicLong();
        coordinator = new SpillWatermarkCoordinator((seq, position, lostEvents) -> {
            confirmed.add(seq);
            lost.addAndGet(lostEvents);
        }, lost::addAndGet,
                clock::get);
        spillHeld(HOPELESS_SIZE, 0);
        clock.addAndGet(TimeUnit.MINUTES.toNanos(45));

        try (SpillReplayService service = service(1)) {
            assertEquals(45 * 60.0, service.oldestHeldAgeSeconds(), 0.001);
            firstLook(service);
            tickWithFreshWrite(service);
            assertEquals(0.0, service.oldestHeldAgeSeconds());
        }
    }

    /**
     * Regression guard for the reasoning in ADR-0008 that makes a ClickHouse circuit-breaker
     * predicate unnecessary: while fresh writes succeed, the breaker's failure count is reset between
     * the hopeless file's replays, so the file alone does not open it. Not a red-first test — the
     * breaker already behaves this way; it pins the assumption the decision rests on.
     */
    @Test
    @DisplayName("Безнадёжный файл при идущих свежих записях не открывает circuit breaker")
    void hopelessFileDoesNotOpenBreakerWhileFreshWritesSucceed() throws Exception {
        CircuitBreaker breaker = CircuitBreaker.builder("test-clickhouse").failureThreshold(3).build();
        primaryWriter.breaker = breaker;
        spillHeld(HOPELESS_SIZE, 0);

        try (SpillReplayService service = new SpillReplayService(spillWriter, primaryWriter,
                breaker::getProbeState, DESTINATION, metrics, null,
                new SpillReplayService.Settings(3600, 72, true, 0, EXPORTER, QUALIFIER))) {
            service.setSpillWatermarkCoordinator(coordinator);
            for (int i = 0; i < 10; i++) {
                breaker.execute(() -> "fresh write");
                service.recordAcceptance();
                service.replayPending();
            }
        }

        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    /**
     * The breaker counts failures in a row, and the default threshold is 5. Before, a pass tried every
     * file, so five hopeless files — new ones too, not yet known to be hopeless — failed in a row and
     * opened it, and fresh writes started spilling. A pass now stops at its first failure, and fresh
     * writes between passes reset the count.
     */
    @Test
    @DisplayName("Пять безнадёжных файлов в одном проходе не открывают circuit breaker с порогом 5")
    void runOfHopelessFilesDoesNotOpenBreaker() throws Exception {
        CircuitBreaker breaker = CircuitBreaker.builder("test-clickhouse").failureThreshold(5).build();
        primaryWriter.breaker = breaker;
        for (long seq = 0; seq < 5; seq++) {
            spillHeld(HOPELESS_SIZE, seq);
        }

        try (SpillReplayService service = new SpillReplayService(spillWriter, primaryWriter,
                breaker::getProbeState, DESTINATION, metrics, null,
                new SpillReplayService.Settings(3600, 72, true, 0, EXPORTER, QUALIFIER))) {
            service.setSpillWatermarkCoordinator(coordinator);
            for (int pass = 0; pass < 10; pass++) {
                breaker.execute(() -> "fresh write");
                service.recordAcceptance();
                service.replayPending();
                assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(), "after pass " + pass);
            }
        }
    }

    /**
     * A pass stops at its first failure, so a file that failed goes last, behind the files that were
     * waiting with it, or it would block them every pass.
     */
    @Test
    @DisplayName("Упавший файл встаёт за теми, кто ждал вместе с ним")
    void failedFileGoesBehindFilesThatWereWaiting() throws IOException {
        spillHeld(5, 0);
        spillHeld(4, 1);

        try (SpillReplayService service = service(3)) {
            primaryWriter.rejectEverything = true;
            service.replayPending();                   // the older file fails and stops the pass
            primaryWriter.rejectEverything = false;
            primaryWriter.attempts.clear();
            service.replayPending();
        }

        assertEquals(List.of(4, 5), primaryWriter.attempts);
    }

    /**
     * The recoverable file got a counted failure from a fault of its own while the storage took other
     * data; the hopeless one then failed during an outage. On an idle exporter the hopeless file's
     * failures never count — nothing is accepted in between — so if files with counted failures went
     * last, the pass would stop on the hopeless file every time and the recoverable one would wait for
     * its TTL. The file that failed longest ago goes first, whatever its counts.
     */
    @Test
    @DisplayName("Безнадёжный файл без засчитанных неудач не держит восстановимый с засчитанными")
    void uncountedHopelessFileDoesNotHoldCountedRecoverableOnIdleExporter() throws IOException {
        Path recoverable = spillHeld(5, 0);

        try (SpillReplayService service = service(3)) {
            primaryWriter.rejectEverything = true;
            firstLook(service);                        // recoverable fails, uncounted
            tickWithFreshWrite(service);               // recoverable fails again, now counted
            spillHeld(HOPELESS_SIZE, 1);
            service.replayPending();                   // hopeless fails with nothing accepted: uncounted
            primaryWriter.rejectEverything = false;
            for (int pass = 0; pass < 3; pass++) {
                service.replayPending();               // no fresh writes: the exporter is idle
            }
        }

        assertFalse(Files.exists(recoverable), "the recoverable file must get its turn");
        assertTrue(confirmed.contains(0L));
    }

    /**
     * Both failed during a short outage, the hopeless one first. On an idle exporter nothing but the
     * recoverable file could make the hopeless one's failure count — so if the pass kept stopping on
     * the hopeless file, the recoverable one would wait for its TTL, where develop would have delivered
     * it next pass.
     */
    @Test
    @DisplayName("Первым идёт файл, упавший раньше всех: восстановимый не ждёт безнадёжного")
    void fileThatFailedLongestAgoGoesFirstOnIdleExporter() throws IOException {
        Path hopeless = spillHeld(HOPELESS_SIZE, 0);
        Path recoverable = spillHeld(5, 1);

        try (SpillReplayService service = service(3)) {
            primaryWriter.rejectEverything = true;
            service.replayPending();                   // the hopeless file fails, uncounted
            service.replayPending();                   // the recoverable one fails, uncounted
            primaryWriter.rejectEverything = false;
            for (int pass = 0; pass < 3; pass++) {
                service.replayPending();               // no fresh writes: the exporter is idle
            }
        }

        assertFalse(Files.exists(recoverable), "the recoverable file must get its turn");
        assertTrue(confirmed.contains(1L));
        assertTrue(Files.exists(hopeless), "one replay of another file is one counted failure, below 3");
    }

    /**
     * With quarantine disabled a hopeless file stays in the buffer until its TTL; if it stood in front
     * of a recoverable file with counted failures, that one would wait as long.
     */
    @Test
    @DisplayName("С выключенным карантином безнадёжный файл не держит восстановимый")
    void hopelessFileDoesNotHoldRecoverableWhenQuarantineDisabled() throws IOException {
        spillHeld(HOPELESS_SIZE, 0);
        Path recoverable = spillHeld(5, 1);

        try (SpillReplayService service = service(0)) {
            primaryWriter.rejectEverything = true;
            firstLook(service);                        // hopeless fails, the pass stops
            firstLook(service);                        // recoverable fails, the pass stops
            tickWithFreshWrite(service);               // hopeless fails again, now counted
            tickWithFreshWrite(service);               // recoverable fails again, now counted
            primaryWriter.rejectEverything = false;
            for (int pass = 0; pass < 3; pass++) {
                tickWithFreshWrite(service);
            }
        }

        assertFalse(Files.exists(recoverable), "the recoverable file must get its turn");
    }

    /**
     * A released file is the only copy of its events, and its loss belongs to the exporter through
     * the session's coordinator. Before a session attaches one there is nowhere to charge it, and a
     * count held in the service would die with it if the session never got that far — so the file
     * waits, in quarantine and in the buffer alike (ADR-0008).
     */
    @Test
    @DisplayName("Отпустивший курсор файл в карантине не удаляется по TTL, пока координатор не подключён")
    void releasedFileInQuarantineWaitsForCoordinatorBeforeTtlDeletion() throws IOException {
        assertReleasedFileWaitsForCoordinator(
                releasedFileTwoHoursOld(spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY)));
    }

    /** The operator returns a released file to the buffer with its mark; the same rule holds there. */
    @Test
    @DisplayName("Отпустивший курсор файл в буфере не удаляется по TTL, пока координатор не подключён")
    void releasedFileInBufferWaitsForCoordinatorBeforeTtlDeletion() throws IOException {
        assertReleasedFileWaitsForCoordinator(releasedFileTwoHoursOld(spillDir));
    }

    private void assertReleasedFileWaitsForCoordinator(Path released) {
        storageState.set(CircuitBreaker.State.OPEN);    // replay waits, so only TTL can remove it

        try (SpillReplayService service = serviceWithOneHourTtl()) {
            service.replayPending();
            assertTrue(Files.exists(released), "no coordinator yet: nowhere to charge the loss");

            service.setSpillWatermarkCoordinator(coordinator);
            service.replayPending();
        }

        assertFalse(Files.exists(released));
        assertEquals(HOPELESS_SIZE, lost.get());
    }

    /**
     * The runbook tells the operator to move a released file back into the buffer with its mark. If
     * it is then deleted there — by TTL or by eviction — that is the same loss as in quarantine.
     */
    @Test
    @DisplayName("Отпустивший курсор файл, возвращённый в буфер, при удалении по TTL — потеря")
    void releasedFileReturnedToBufferIsChargedWhenBufferTtlDeletesIt() throws IOException {
        Path returned = releasedFileTwoHoursOld(spillDir);
        storageState.set(CircuitBreaker.State.OPEN);    // replay waits, so only TTL can remove it

        try (SpillReplayService service = serviceWithOneHourTtl()) {
            service.setSpillWatermarkCoordinator(coordinator);
            service.replayPending();
        }

        assertFalse(Files.exists(returned));
        assertEquals(HOPELESS_SIZE, lost.get());
    }

    @Test
    @DisplayName("Проход останавливается на первой неудаче")
    void passStopsAtFirstFailure() throws IOException {
        spillHeld(HOPELESS_SIZE, 0);
        spillHeld(5, 1);

        try (SpillReplayService service = service(3)) {
            service.replayPending();
        }

        assertEquals(List.of(HOPELESS_SIZE), primaryWriter.attempts, "the newer file waits for the next pass");
    }

    /**
     * Idle exporter, no hopeless batch at all: a recoverable file got a counted failure while fresh
     * writes went through, then the storage went down briefly and the file's uncounted failures — one
     * per pass, nothing in between to reset the run — opened the breaker. The breaker leaves OPEN only
     * on a call, and nothing but replay would make one: if replay skipped files with counted failures
     * in HALF_OPEN, this one would hold the cursor until fresh events came or its TTL ran out.
     * The builder takes no zero wait, hence the millisecond one and the short sleep past it.
     */
    @Test
    @DisplayName("Circuit breaker, открытый неудачами replay на простаивающей ИБ, replay закрывает сам")
    void replayProbesBreakerItOpenedEvenWhenEveryFileHasCountedFailures() throws Exception {
        CircuitBreaker breaker = CircuitBreaker.builder("test-idle").failureThreshold(3)
                .waitDurationInOpenState(Duration.ofMillis(1)).permittedCallsInHalfOpen(1).build();
        primaryWriter.breaker = breaker;
        Path recoverable = spillHeld(5, 0);

        try (SpillReplayService service = new SpillReplayService(spillWriter, primaryWriter,
                breaker::getProbeState, DESTINATION, metrics, null,
                new SpillReplayService.Settings(3600, 72, true, 3, EXPORTER, QUALIFIER))) {
            service.setSpillWatermarkCoordinator(coordinator);
            primaryWriter.rejectEverything = true;
            firstLook(service);                        // fails, uncounted
            tickWithFreshWrite(service);               // fails while fresh writes go through: counted
            service.replayPending();                   // idle: the third failure in a row opens it
            assertEquals(CircuitBreaker.State.OPEN, breaker.getState());
            primaryWriter.rejectEverything = false;    // the storage is back
            Thread.sleep(5);
            service.replayPending();
        }

        assertFalse(Files.exists(recoverable), "replay must make the probe call itself");
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
    }

    /**
     * Hopeless A and recoverable C both carry counted failures, and the breaker waits in OPEN on an
     * idle exporter. The probe goes to the file that has waited longest; A fails and the breaker waits
     * once more, and the next probe goes to C, since A has just failed. The writer plays the breaker.
     */
    @Test
    @DisplayName("В HALF_OPEN пробный вызов переходит от упавшего безнадёжного файла к восстановимому")
    void halfOpenProbeRotatesAmongFilesWithCountedFailures() throws IOException {
        Path hopeless = spillHeld(HOPELESS_SIZE, 0);
        Path recoverable = spillHeld(5, 1);

        try (SpillReplayService service = service(0)) {
            primaryWriter.rejectEverything = true;
            firstLook(service);                        // hopeless fails, the pass stops
            firstLook(service);                        // recoverable fails, the pass stops
            tickWithFreshWrite(service);               // hopeless fails again, now counted
            tickWithFreshWrite(service);               // recoverable fails again, now counted
            primaryWriter.rejectEverything = false;
            primaryWriter.probeState = storageState;
            for (int wait = 0; wait < 2; wait++) {
                storageState.set(CircuitBreaker.State.HALF_OPEN);    // the breaker's wait is over
                service.replayPending();               // no fresh writes: the exporter is idle
            }
        }

        assertFalse(Files.exists(recoverable), "the probe must reach the recoverable file");
        assertTrue(Files.exists(hopeless), "quarantine is off");
    }

    /** Rejects the hopeless batch (or everything), accepts the rest, and records what it was asked. */
    private static final class RejectingWriter implements EventLogWriter {
        final List<Integer> attempts = new ArrayList<>();
        volatile boolean rejectEverything;
        /** When set, answers as a storage does when its breaker does not let the call through. */
        volatile boolean breakerRefuses;
        volatile CircuitBreaker breaker;
        /** When set, plays the breaker's half-open probe: the call's outcome closes or reopens it. */
        volatile AtomicReference<CircuitBreaker.State> probeState;

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            attempts.add(entities.size());
            if (breakerRefuses) {
                return CompletableFuture.failedFuture(new CircuitBreakerOpenException("test", Duration.ZERO));
            }
            boolean reject = rejectEverything || entities.size() == HOPELESS_SIZE
                    || entities.size() == OTHER_HOPELESS_SIZE;
            if (breaker != null) {
                try {
                    breaker.execute(() -> {
                        if (reject) {
                            throw new IllegalStateException("rejected");
                        }
                        return null;
                    });
                } catch (Exception e) {
                    return CompletableFuture.failedFuture(e);
                }
                return CompletableFuture.completedFuture(null);
            }
            AtomicReference<CircuitBreaker.State> probe = probeState;
            if (probe != null && probe.get() == CircuitBreaker.State.HALF_OPEN) {
                probe.set(reject ? CircuitBreaker.State.OPEN : CircuitBreaker.State.CLOSED);
            }
            return reject
                    ? CompletableFuture.failedFuture(new IllegalStateException("400 Bad Request: rejected"))
                    : CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}
