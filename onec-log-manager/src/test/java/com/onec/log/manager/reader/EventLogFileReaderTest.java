package com.onec.log.manager.reader;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.manager.watch.FakeWatch;
import com.onec.log.manager.watch.FolderWatchHub;
import com.onec.log.manager.watch.FolderWatchHubs;
import com.onec.log.model.EventLogItem;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.parser.reader.LgpReaderConfig;
import com.onec.log.parser.reader.ParserMetrics;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.MockLogFileGenerator;
import com.onec.log.testkit.ReadFileDeletion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class EventLogFileReaderTest {

    @TempDir
    Path tempDir;

    private EventLogReaderSettings settings;

    @BeforeEach
    void setUp() throws IOException {
        MockLogFileGenerator.generateLgfFile(tempDir.resolve("1Cv8.lgf"));
        settings = new EventLogReaderSettings();
        settings.setLogFolder(tempDir.toString());
        settings.setLiveMode(false);
        settings.setTimeZone(ZoneId.systemDefault());
    }

    @Test
    void readNextEventLogItem_readsEventsFromLgpFile() throws IOException {
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 5);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;

            int count = 0;
            EventLogItem item;
            while ((item = reader.readNextEventLogItem(token)) != null) {
                assertNotNull(item);
                count++;
            }

            assertEquals(5, count);
        }
    }

    @Test
    void readNextEventLogItem_returnsNullWhenNoEvents() throws IOException {
        MockLogFileGenerator.create()
                .withHeader(true)
                .generate(tempDir.resolve("empty.lgp"));

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            EventLogItem item = reader.readNextEventLogItem(token);
            assertNull(item);
        }
    }

    @Test
    void readNextEventLogItem_respectsCancellationToken() throws IOException {
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 100);

        AtomicBoolean cancelled = new AtomicBoolean(false);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = cancelled::get;

            int count = 0;
            while (reader.readNextEventLogItem(token) != null) {
                count++;
                if (count >= 10) {
                    cancelled.set(true);
                }
            }

            assertTrue(count <= 11);
        }
    }

    @Test
    void readNextEventLogItem_handlesFileRotation() throws IOException {
        Path file1 = tempDir.resolve("20230101120000.lgp");
        Path file2 = tempDir.resolve("20230101130000.lgp");

        MockLogFileGenerator.generateLgpFile(file1, 3);
        MockLogFileGenerator.generateLgpFile(file2, 2);

        // Гарантируем порядок обработки файлов по lastModified
        file1.toFile().setLastModified(1000L);
        file2.toFile().setLastModified(2000L);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;

            int count = 0;
            while (reader.readNextEventLogItem(token) != null) {
                count++;
            }

            assertEquals(5, count);
        }
    }

    // === rotation tail drain (#11) ================================================================

    /**
     * 1C keeps appending to a {@code .lgp} for a while after creating its successor. Switching on the
     * first {@code null} drops whatever lands in that window, permanently: the reader never goes back
     * to a file it closed, and the cursor never moved past those events either.
     */
    @Test
    void rotation_drainsTailWrittenAfterNextFileAppeared() throws IOException {
        Path c1 = tempDir.resolve("20230101120000.lgp");
        MockLogFileGenerator.generateLgpFile(c1, 3);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;

            List<String> comments = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                comments.add(reader.readNextEventLogItem(token).getComment());
            }

            // Rotation happens, and only then does 1C flush the tail of the old file.
            MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101130000.lgp"), 2);
            MockLogFileGenerator.appendLgpEvents(c1, 2, LocalDateTime.of(2024, 1, 15, 11, 0));

            EventLogItem item;
            while ((item = reader.readNextEventLogItem(token)) != null) {
                comments.add(item.getComment());
            }

            assertEquals(
                    List.of("Comment 0", "Comment 1", "Comment 2",  // C1, read before rotation
                            "Appended 0", "Appended 1",              // C1 tail, written after rotation
                            "Comment 0", "Comment 1"),               // C2
                    comments,
                    "the tail of the old file must be drained before switching, and in order");
        }
    }

    /**
     * A half-written event must not be mistaken for the end of the file.
     *
     * <p>This is what makes "reader position == file size" the wrong drain criterion: the parser has
     * already consumed the partial record into its incomplete-node buffer, so the position is at EOF
     * while the event is still unread. Switching there discards the buffer and loses the event for
     * good.
     */
    @Test
    void rotation_waitsForIncompleteEventToBeCompleted() throws Exception {
        settings.setRotationDrainTimeoutMs(10_000);
        Path c1 = tempDir.resolve("20230101120000.lgp");
        MockLogFileGenerator.generateLgpFile(c1, 2);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            assertEquals("Comment 0", reader.readNextEventLogItem(token).getComment());
            assertEquals("Comment 1", reader.readNextEventLogItem(token).getComment());

            MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101130000.lgp"), 1);
            MockLogFileGenerator.appendPartialLgpEvent(c1);

            Thread writer = new Thread(() -> {
                try {
                    Thread.sleep(300);
                    MockLogFileGenerator.completePartialLgpEvent(c1);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            writer.start();

            List<String> comments = new ArrayList<>();
            EventLogItem item;
            while ((item = reader.readNextEventLogItem(token)) != null) {
                comments.add(item.getComment());
            }
            writer.join(5_000);

            assertEquals(List.of("partial tail", "Comment 0"), comments,
                    "the half-written event must be read once completed, before switching files");
        }
    }

    /** No tail to drain must mean no delay: the switch happens on the first check. */
    @Test
    void rotation_switchesWhenOldFileIsQuiet() throws IOException {
        settings.setRotationDrainTimeoutMs(30_000);
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101120000.lgp"), 2);
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101130000.lgp"), 2);

        long startNanos = System.nanoTime();
        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            int count = 0;
            while (reader.readNextEventLogItem(token) != null) {
                count++;
            }
            assertEquals(4, count);
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertTrue(elapsedMs < 5_000,
                "a quiet file must not wait out the drain deadline, but took " + elapsedMs + "ms");
    }

    /**
     * A file that never stops growing must not stall the rotation forever — but the switch is loud,
     * because from that point on the old file's tail really is dropped.
     */
    @Test
    void rotation_continuouslyGrowingOldFile_switchesWithinDeadline() throws Exception {
        settings.setRotationDrainTimeoutMs(300);
        Path c1 = tempDir.resolve("20230101120000.lgp");
        Path c2 = tempDir.resolve("20230101130000.lgp");
        MockLogFileGenerator.generateLgpFile(c1, 1);

        AtomicBoolean keepWriting = new AtomicBoolean(true);
        Thread writer = new Thread(() -> {
            try {
                while (keepWriting.get()) {
                    MockLogFileGenerator.appendLgpEvents(c1, 1, LocalDateTime.of(2024, 1, 15, 12, 0));
                    Thread.sleep(20);
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            assertEquals("Comment 0", reader.readNextEventLogItem(token).getComment());

            MockLogFileGenerator.generateLgpFile(c2, 1);
            // C1 keeps growing, so its lastModified overtakes C2's — the selector must still switch
            // forward by name rather than swinging back to C1 and re-reading it from offset 0.
            writer.start();

            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!"20230101130000.lgp".equals(reader.getLgpFileName())
                    && System.nanoTime() < deadlineNanos) {
                reader.readNextEventLogItem(token);
            }

            assertEquals("20230101130000.lgp", reader.getLgpFileName(),
                    "the drain deadline must force the switch to the captured candidate");
        } finally {
            keepWriting.set(false);
            writer.join(5_000);
        }
    }

    /**
     * Once a file is open the selector only moves forward by name. Going back would reopen the older
     * file at offset 0 — a full re-read that produces duplicates with fresh ids, which the cursor's
     * monotonicity guard cannot filter.
     *
     * <p>Reachable today because a growing old file keeps overtaking the new one on
     * {@code lastModified}, which is exactly the state the forced switch above leaves behind.
     */
    @Test
    void rotation_doesNotReturnToAbandonedFile() throws IOException {
        Path c1 = tempDir.resolve("20230101120000.lgp");
        Path c2 = tempDir.resolve("20230101130000.lgp");
        MockLogFileGenerator.generateLgpFile(c1, 1);
        MockLogFileGenerator.generateLgpFile(c2, 1);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;

            List<String> comments = new ArrayList<>();
            comments.add(reader.readNextEventLogItem(token).getComment()); // C1
            comments.add(reader.readNextEventLogItem(token).getComment()); // C2 after the switch
            assertEquals("20230101130000.lgp", reader.getLgpFileName());

            // 1C flushes a late tail into the abandoned file: its lastModified now exceeds C2's.
            MockLogFileGenerator.appendLgpEvents(c1, 2, LocalDateTime.of(2024, 1, 15, 11, 0));

            EventLogItem item;
            while ((item = reader.readNextEventLogItem(token)) != null) {
                comments.add(item.getComment());
            }

            assertEquals(List.of("Comment 0", "Comment 0"), comments,
                    "the reader must not swing back to the abandoned file and re-read it from zero");
            assertEquals("20230101130000.lgp", reader.getLgpFileName());
        }
    }

    /**
     * The skip-WARN must fire only for a file that appeared <em>after</em> the export started.
     * History already in the folder (retention, files behind a resumed cursor) and files this
     * reader has finished with are the normal steady state — warning about them on every folder
     * scan would bury the one WARN that matters under hundreds of false alarms.
     */
    @Test
    void rotation_skipWarnFiresOnlyForFilesAppearingAfterStart() throws IOException {
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101110000.lgp"), 1); // history
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101120000.lgp"), 1); // cursor file
        settings.setLgpFileName("20230101120000.lgp");

        Logger readerLogger = (Logger) LoggerFactory.getLogger(EventLogFileReader.class);
        var warns = new ListAppender<ILoggingEvent>();
        warns.start();
        readerLogger.addAppender(warns);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            assertEquals("Comment 0", reader.readNextEventLogItem(token).getComment());
            assertNull(reader.readNextEventLogItem(token), "no next file yet: session ends");

            List<String> skipWarns = warns.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("Skipping .lgp file"))
                    .toList();
            assertEquals(List.of(), skipWarns,
                    "pre-existing history behind the cursor must be skipped quietly");

            // A restored archive lands in the live folder, together with a legitimate successor.
            MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101100000.lgp"), 1);
            MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101130000.lgp"), 1);

            List<String> comments = new ArrayList<>();
            EventLogItem item;
            while ((item = reader.readNextEventLogItem(token)) != null) {
                comments.add(item.getComment());
            }

            assertEquals(List.of("Comment 0"), comments, "only the successor is read");
            assertEquals("20230101130000.lgp", reader.getLgpFileName());

            skipWarns = warns.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("Skipping .lgp file"))
                    .toList();
            assertEquals(1, skipWarns.size(),
                    "exactly one WARN: the late arrival, not the history and not the drained file");
            assertTrue(skipWarns.getFirst().contains("20230101100000.lgp"),
                    "the WARN must name the anomalous file, got: " + skipWarns.getFirst());
        } finally {
            readerLogger.detachAppender(warns);
        }
    }

    /**
     * An interrupt during the drain means the session is ending: the reader must stop promptly
     * instead of busy-spinning until the deadline and force-switching (with its "events are lost"
     * WARN) on the way out. Nothing is lost — the cursor still points into the old file, so a
     * restart resumes the drain from there.
     */
    @Test
    void rotation_interruptDuringDrain_endsSessionWithoutForcedSwitch() throws IOException {
        settings.setRotationDrainTimeoutMs(30_000);
        Path c1 = tempDir.resolve("20230101120000.lgp");
        MockLogFileGenerator.generateLgpFile(c1, 1);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            assertEquals("Comment 0", reader.readNextEventLogItem(token).getComment());

            MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101130000.lgp"), 1);
            MockLogFileGenerator.appendPartialLgpEvent(c1); // drain cannot finish cleanly

            long startNanos = System.nanoTime();
            Thread.currentThread().interrupt();
            EventLogItem item = reader.readNextEventLogItem(token);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertTrue(Thread.interrupted(), "the interrupt flag must be preserved for the caller");
            assertNull(item, "an interrupted session ends instead of draining on");
            assertTrue(elapsedMs < 5_000,
                    "the session must end well before the 30s drain deadline, took " + elapsedMs + "ms");
            assertEquals("20230101120000.lgp", reader.getLgpFileName(),
                    "no forced switch: the cursor stays on the old file so a restart resumes the drain");
        }
    }

    // --- #161: .lgp, заменённый файлом с тем же именем, читается заново ---

    private static final String REPLACED = "The .lgp file ";

    private static void writeLgp(Path path, String... comments) throws IOException {
        MockLogFileGenerator generator = MockLogFileGenerator.create().withHeader(true);
        LocalDateTime time = LocalDateTime.of(2024, 1, 15, 10, 0);
        for (int i = 0; i < comments.length; i++) {
            generator.addStandardEvent(new MockLogFileGenerator.StandardEvent(
                    time.plusSeconds(i), "N", 1, 1, 1, 1, "I", comments[i]));
        }
        generator.generate(path);
    }

    /** Подкладывает под имя {@code target} новый файл, как это делает {@code rename}: inode у имени другой. */
    private void replaceWith(Path target, String... comments) throws IOException {
        Path replacement = tempDir.resolve("replacement.tmp");
        writeLgp(replacement, comments);
        Files.move(replacement, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static Object fileKey(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class).fileKey();
    }

    /** Читает до конца сессии, но не больше {@code limit} событий: зацикленное перечитывание не вешает тест. */
    private static List<String> readRest(EventLogFileReader reader, int limit) {
        List<String> comments = new ArrayList<>();
        EventLogItem item;
        while (comments.size() < limit && (item = reader.readNextEventLogItem(() -> false)) != null) {
            comments.add(item.getComment());
        }
        return comments;
    }

    /**
     * T1. {@code B} заменён {@code B'} с тем же именем: дочитывается хвост {@code B}, затем {@code B'} с начала,
     * с WARN, который называет файл; прочитанная история {@code A} не перечитывается.
     */
    @Test
    void replacedFile_tailOfOldThenNewFromStart() throws IOException {
        Path a = tempDir.resolve("20230101110000.lgp");
        Path b = tempDir.resolve("20230101120000.lgp");
        writeLgp(a, "A0");
        writeLgp(b, "B0", "B1", "B2");
        assumeTrue(fileKey(b) != null, "файловая система без ключей файлов (Windows): проверки замены нет");

        try (CapturedLog log = CapturedLog.of(EventLogFileReader.class);
             EventLogFileReader reader = new EventLogFileReader(settings)) {
            List<String> comments = new ArrayList<>(readRest(reader, 2));
            assertEquals(List.of("A0", "B0"), comments);

            replaceWith(b, "B'0", "B'1");
            comments.addAll(readRest(reader, 20));

            assertEquals(List.of("A0", "B0", "B1", "B2", "B'0", "B'1"), comments,
                    "хвост заменённого файла, затем новый файл с начала; история не перечитывается");
            List<ILoggingEvent> warns = log.events(Level.WARN, REPLACED);
            assertEquals(1, warns.size(), "одна строка WARN о замене");
            assertTrue(warns.getFirst().getFormattedMessage().contains("'20230101120000.lgp' was replaced"),
                    warns.getFirst().getFormattedMessage());
        }
    }

    /** T2. Дописанный файл — тот же {@code fileKey}: не переоткрывается, WARN нет, дублей нет. */
    @Test
    void appendedFile_isNotReopened() throws IOException {
        Path b = tempDir.resolve("20230101120000.lgp");
        writeLgp(b, "B0", "B1");
        assumeTrue(fileKey(b) != null, "файловая система без ключей файлов (Windows): проверки замены нет");

        try (CapturedLog log = CapturedLog.of(EventLogFileReader.class);
             EventLogFileReader reader = new EventLogFileReader(settings)) {
            assertEquals(List.of("B0", "B1"), readRest(reader, 20));

            MockLogFileGenerator.appendLgpEvents(b, 2, LocalDateTime.of(2024, 1, 15, 11, 0));

            assertEquals(List.of("Appended 0", "Appended 1"), readRest(reader, 20), "только дописанное, без дублей");
            assertEquals(List.of(), log.events(Level.WARN, REPLACED));
        }
    }

    // --- #161: удалённый .lgp дочитывается, дальше — следующий по имени ---

    /**
     * T3. {@code B} удалён после частичного чтения, появился {@code C}: дочитывается хвост {@code B}, затем
     * {@code C}. Наблюдатель удаления освобождал читатель, хвост терялся, а первый выбор файла заново — по
     * {@code lastModified}, без оглядки на текущее имя — уводил экспорт назад, к {@code A}.
     */
    @Test
    void deletedFile_tailIsReadThenTheNextByName() throws Exception {
        Path a = tempDir.resolve("20230101110000.lgp");
        Path b = tempDir.resolve("20230101120000.lgp");
        writeLgp(a, "A0");
        writeLgp(b, "B0", "B1", "B2");

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            assertEquals(List.of("A0", "B0"), readRest(reader, 2));

            Files.delete(b);
            writeLgp(tempDir.resolve("20230101130000.lgp"), "C0");
            Thread.sleep(ReadFileDeletion.NOTICE_MS);

            assertEquals(List.of("B1", "B2", "C0"), readRest(reader, 20),
                    "хвост удалённого файла, затем следующий по имени; история не перечитывается");
        }
    }

    /**
     * T5. Единственный {@code B} удалён, замены нет: не переоткрывается, {@code LogFileNotFoundException} нет,
     * читатель ждёт новых файлов.
     */
    @Test
    void deletedFileWithoutSuccessor_isNotReopened_andTheReaderWaits() throws Exception {
        settings.setLiveMode(true);
        settings.setReadingTimeoutMs(200);
        Path b = tempDir.resolve("20230101120000.lgp");
        writeLgp(b, "B0", "B1");

        try (CapturedLog log = CapturedLog.of(EventLogFileReader.class);
             EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            assertEquals("B0", reader.readNextEventLogItem(token).getComment());

            Files.delete(b);

            assertEquals("B1", reader.readNextEventLogItem(token).getComment());
            assertThrows(EventLogReaderTimeoutException.class, () -> reader.readNextEventLogItem(token),
                    "дочитав удалённый файл, читатель ждёт следующий");
            assertEquals("20230101120000.lgp", reader.getLgpFileName());
            assertEquals(List.of(), log.events(Level.WARN, REPLACED));
        }
    }

    @Test
    void getLgpFileName_returnsCurrentFileName() throws IOException {
        Path lgpFile = tempDir.resolve("current.lgp");
        MockLogFileGenerator.generateLgpFile(lgpFile, 1);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            reader.readNextEventLogItem(token);

            String fileName = reader.getLgpFileName();
            assertNotNull(fileName);
            assertTrue(fileName.contains("current.lgp"));
        }
    }

    @Test
    void getLgpFileName_returnsNullBeforeReading() {
        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            assertNull(reader.getLgpFileName());
        }
    }

    @Test
    void close_isIdempotent() throws IOException {
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 1);

        EventLogFileReader reader = new EventLogFileReader(settings);
        CancellationToken token = () -> false;
        reader.readNextEventLogItem(token);

        assertDoesNotThrow(() -> {
            reader.close();
            reader.close();
        });
    }

    @Test
    void readNextEventLogItem_incrementsItemId() throws IOException {
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 5);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;

            long previousId = 0;
            EventLogItem item;
            while ((item = reader.readNextEventLogItem(token)) != null) {
                assertTrue(item.getId() > previousId);
                previousId = item.getId();
            }

            assertEquals(5, previousId);
        }
    }

    @Test
    void readNextEventLogItem_usesSettingsStartPosition() throws IOException {
        settings.getItemId().set(100);
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 3);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;

            EventLogItem firstItem = reader.readNextEventLogItem(token);
            assertNotNull(firstItem);
            assertEquals(101, firstItem.getId());
        }
    }

    @Test
    void liveMode_throwsTimeoutExceptionWhenNoNewEvents() throws IOException {
        settings.setLiveMode(true);
        settings.setReadingTimeoutMs(100);
        MockLogFileGenerator.create()
                .withHeader(true)
                .generate(tempDir.resolve("empty.lgp"));

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;

            assertThrows(EventLogReaderTimeoutException.class, () -> {
                reader.readNextEventLogItem(token);
            });
        }
    }

    @Test
    void archiveMode_returnsNullWhenNoMoreEvents() throws IOException {
        settings.setLiveMode(false);
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 2);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;

            int count = 0;
            while (reader.readNextEventLogItem(token) != null) {
                count++;
            }

            assertEquals(2, count);
        }
    }

    @Test
    void readNextEventLogItem_skipsEventsBeforeDate() throws IOException {
        LocalDateTime skipBefore = LocalDateTime.now().plusMinutes(1);
        settings.setSkipEventsBeforeDate(skipBefore);

        Path file1 = tempDir.resolve("old.lgp");
        MockLogFileGenerator.create()
                .withHeader(true)
                .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                        LocalDateTime.now().minusHours(1), "N", 1, 1, 1, 1, "I", "Old event"))
                .generate(file1);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            CancellationToken token = () -> false;
            EventLogItem item = reader.readNextEventLogItem(token);
            assertNull(item);
        }
    }

    @Test
    void constructor_initializesWithStartPosition() throws IOException {
        Path lgpFile = tempDir.resolve("test.lgp");
        MockLogFileGenerator.generateLgpFile(lgpFile, 10);

        settings.setLgpFileName("test.lgp");
        settings.setLgpStartPosition(0);

        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            String fileName = reader.getLgpFileName();
            assertNotNull(fileName);
            assertTrue(fileName.contains("test.lgp"));
        }
    }

    // --- #139, #161: потеря наблюдения пишется, чтение идёт дальше опросом; наблюдение — общее ---

    private static final String MDC_KEY = "infobase";
    private static final String LOST_WATCH = "Lost the watch on the log folder ";
    private static final String WATCH_BROKE = "Watching the log folder ";

    /** {@code Error}, которого у настоящего {@code WatchService} не бывает: отличим от любого чужого. */
    static final class InjectedError extends Error {
        InjectedError() {
            super("injected for the test");
        }
    }

    private EventLogFileReader liveReaderOver(FolderWatchHub hub) throws IOException {
        settings.setLiveMode(true);
        settings.setReadingTimeoutMs(200);
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("20230101120000.lgp"), 1);
        return new EventLogFileReader(settings, null, null, null, null, hub);
    }

    /**
     * Читатель дочитал файл, наблюдения нет: пустое ожидание кончается таймаутом, а дописанное
     * событие следующее чтение берёт опросом.
     */
    private void assertReadingGoesOnByPolling(EventLogFileReader reader) throws IOException {
        CancellationToken token = () -> false;
        assertThrows(EventLogReaderTimeoutException.class, () -> reader.readNextEventLogItem(token));
        MockLogFileGenerator.appendLgpEvents(tempDir.resolve("20230101120000.lgp"), 1, LocalDateTime.of(2024, 1, 15, 11, 0));
        assertEquals("Appended 0", reader.readNextEventLogItem(token).getComment());
    }

    /**
     * T19. Общее наблюдение не создалось (лимит экземпляров inotify): одна строка WARN без стектрейса с папкой и
     * причиной, в MDC — MDC потока чтения; чтение идёт дальше опросом.
     */
    @Test
    void folderWatchFailedToOpen_warnsOnce_andReadingGoesOnByPolling() throws IOException {
        FolderWatchHub hub = FolderWatchHubs.failingToOpen(
                new IOException("User limit of inotify instances reached or too many open files"));
        MDC.put(MDC_KEY, "ib-161");
        try (CapturedLog log = CapturedLog.of(EventLogFileReader.class);
             hub;
             EventLogFileReader reader = liveReaderOver(hub)) {
            assertEquals("Comment 0", reader.readNextEventLogItem(() -> false).getComment());

            List<ILoggingEvent> warns = log.events(Level.WARN, LOST_WATCH);
            assertEquals(1, warns.size());
            ILoggingEvent warn = warns.getFirst();
            assertTrue(warn.getFormattedMessage().startsWith(LOST_WATCH + tempDir + ": java.io.IOException: "
                    + "User limit of inotify instances"), warn.getFormattedMessage());
            assertNull(warn.getThrowableProxy(), "причина среды — одной строкой, без стектрейса");
            assertEquals("ib-161", warn.getMDCPropertyMap().get(MDC_KEY), "строка должна называть ИБ");

            assertReadingGoesOnByPolling(reader);

            assertEquals(1, log.events(Level.WARN, LOST_WATCH).size());
            assertEquals(List.of(), log.events(Level.ERROR));
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    /** T20. Ключ папки перестал быть валидным (папку убрали): WARN, чтение идёт дальше опросом. */
    @Test
    void invalidKey_warns_andReadingGoesOnByPolling() throws IOException {
        FakeWatch watch = new FakeWatch();
        try (CapturedLog log = CapturedLog.of(EventLogFileReader.class);
             FolderWatchHub hub = FolderWatchHubs.over(watch);
             EventLogFileReader reader = liveReaderOver(hub)) {
            assertEquals("Comment 0", reader.readNextEventLogItem(() -> false).getComment());
            FolderWatchHubs.settle(hub, watch);

            watch.invalidate(tempDir);

            await().atMost(5, SECONDS).until(() -> !log.events(Level.WARN, LOST_WATCH).isEmpty());
            ILoggingEvent warn = log.events(Level.WARN, LOST_WATCH).getFirst();
            assertTrue(warn.getFormattedMessage().contains("the watch key is no longer valid"),
                    warn.getFormattedMessage());
            assertNull(warn.getThrowableProxy());

            assertReadingGoesOnByPolling(reader);
            assertEquals(List.of(), log.events(Level.ERROR));
        }
    }

    /**
     * T21. Общее наблюдение погибло ({@code Error} его потока): одна строка ERROR с причиной, без стектрейса — его
     * пишет само общее наблюдение; чтение идёт дальше опросом.
     */
    @Test
    void deathOfTheFolderWatch_isOneErrorLineWithTheCause() throws IOException {
        FakeWatch watch = new FakeWatch();
        try (CapturedLog log = CapturedLog.of(EventLogFileReader.class);
             FolderWatchHub hub = FolderWatchHubs.over(watch);
             EventLogFileReader reader = liveReaderOver(hub)) {
            assertEquals("Comment 0", reader.readNextEventLogItem(() -> false).getComment());
            FolderWatchHubs.settle(hub, watch);

            watch.failTake(new InjectedError());

            await().atMost(5, SECONDS).until(() -> !log.events(Level.ERROR, WATCH_BROKE).isEmpty());
            ILoggingEvent error = log.events(Level.ERROR, WATCH_BROKE).getFirst();
            assertTrue(error.getFormattedMessage().startsWith(WATCH_BROKE + tempDir + " broke: "
                    + InjectedError.class.getName() + ": injected for the test"), error.getFormattedMessage());
            assertNull(error.getThrowableProxy(), "стектрейс пишет общее наблюдение, один раз на все папки");

            assertReadingGoesOnByPolling(reader);
            assertEquals(1, log.events(Level.ERROR).size());
            assertEquals(List.of(), log.events(Level.WARN));
        }
    }

    /** T21. Поток общего наблюдения прерван не закрытием — тоже гибель: ERROR с причиной, а не WARN среды. */
    @Test
    void interruptOfTheFolderWatch_isOneErrorLineWithTheCause() throws IOException {
        FakeWatch watch = new FakeWatch();
        try (CapturedLog log = CapturedLog.of(EventLogFileReader.class);
             FolderWatchHub hub = FolderWatchHubs.over(watch);
             EventLogFileReader reader = liveReaderOver(hub)) {
            assertEquals("Comment 0", reader.readNextEventLogItem(() -> false).getComment());
            FolderWatchHubs.settle(hub, watch);
            await().atMost(5, SECONDS).until(() -> watch.taker() != null);

            watch.taker().interrupt();

            await().atMost(5, SECONDS).until(() -> !log.events(Level.ERROR, WATCH_BROKE).isEmpty());
            ILoggingEvent error = log.events(Level.ERROR, WATCH_BROKE).getFirst();
            assertTrue(error.getFormattedMessage().contains("broke: java.lang.InterruptedException"),
                    error.getFormattedMessage());
            assertNull(error.getThrowableProxy());
            assertEquals(List.of(), log.events(Level.WARN));

            assertReadingGoesOnByPolling(reader);
        }
    }

    /** T22. Закрытие читателя — не потеря: ни WARN, ни ERROR; подписка снята, общее наблюдение не закрыто. */
    @Test
    void close_logsNothing_andUnsubscribes() throws IOException {
        FakeWatch watch = new FakeWatch();
        try (CapturedLog log = CapturedLog.of(EventLogFileReader.class);
             FolderWatchHub hub = FolderWatchHubs.over(watch)) {
            EventLogFileReader reader = liveReaderOver(hub);
            assertEquals("Comment 0", reader.readNextEventLogItem(() -> false).getComment());
            FolderWatchHubs.settle(hub, watch);
            FakeWatch.FakeKey key = watch.key(tempDir);

            reader.close();

            await().atMost(5, SECONDS).until(key::isCancelled);
            assertFalse(watch.isClosed(), "общее наблюдение принадлежит не читателю");
            watch.invalidate(tempDir);
            FolderWatchHubs.settle(hub, watch);
            assertEquals(List.of(), log.events(Level.WARN));
            assertEquals(List.of(), log.events(Level.ERROR));
        }
    }

    /**
     * T23. {@code OVERFLOW} — «могло измениться что угодно»: будит читатель раньше {@code readingTimeout}. Раньше
     * наблюдатель его пропускал, и после переполнения очереди событий читатель ждал до таймаута.
     */
    @Test
    void overflow_wakesTheReaderBeforeTheReadingTimeout() throws Exception {
        FakeWatch watch = new FakeWatch();
        Path lgp = tempDir.resolve("20230101120000.lgp");
        AtomicBoolean read = new AtomicBoolean();
        try (FolderWatchHub hub = FolderWatchHubs.over(watch);
             EventLogFileReader reader = liveReaderOver(hub)) {
            settings.setReadingTimeoutMs(10_000);
            assertEquals("Comment 0", reader.readNextEventLogItem(() -> false).getComment());
            FolderWatchHubs.settle(hub, watch);

            // Событие дописывается, когда читатель уже ждёт: подставное наблюдение о нём молчит, и разбудить читатель
            // может только переполнение. Оно повторяется, пока читатель не проснётся: первое могло прийти раньше,
            // чем он начал ждать.
            Thread overflows = Thread.ofVirtual().start(() -> {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
                try {
                    MockLogFileGenerator.appendLgpEvents(lgp, 1, LocalDateTime.of(2024, 1, 15, 11, 0));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                while (!read.get()) {
                    watch.overflow(tempDir);
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
                }
            });
            long start = System.nanoTime();
            EventLogItem item = reader.readNextEventLogItem(() -> false);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            read.set(true);
            overflows.join(5_000);

            assertEquals("Appended 0", item.getComment());
            assertTrue(elapsedMs >= 400, "читатель должен был ждать события, а вернулся через " + elapsedMs + " мс");
            assertTrue(elapsedMs < 5_000, "OVERFLOW должен будить читатель, а тот ждал " + elapsedMs + " мс");
        } finally {
            read.set(true);
        }
    }

    /**
     * T24. Настоящий {@code WatchService}, своё общее наблюдение прежнего конструктора: дописанное событие читается
     * раньше {@code readingTimeout}. На macOS наблюдение — опрос раз в 2 с.
     */
    @Test
    void realWatch_picksUpAnAppendBeforeTheReadingTimeout() throws Exception {
        settings.setLiveMode(true);
        settings.setReadingTimeoutMs(10_000);
        Path lgp = tempDir.resolve("20230101120000.lgp");
        MockLogFileGenerator.generateLgpFile(lgp, 1);
        AtomicBoolean read = new AtomicBoolean();
        try (EventLogFileReader reader = new EventLogFileReader(settings)) {
            assertEquals("Comment 0", reader.readNextEventLogItem(() -> false).getComment());

            // Дописывать, пока читатель не проснётся: регистрация папки идёт отдельно, и первое изменение могло
            // прийти раньше неё.
            Thread writer = Thread.ofVirtual().start(() -> {
                try {
                    while (!read.get()) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(700));
                        if (!read.get()) {
                            MockLogFileGenerator.appendLgpEvents(lgp, 1, LocalDateTime.of(2024, 1, 15, 11, 0));
                        }
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            long start = System.nanoTime();
            EventLogItem item = reader.readNextEventLogItem(() -> false);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            read.set(true);
            writer.join(5_000);

            assertEquals("Appended 0", item.getComment());
            assertTrue(elapsedMs < 8_000, "изменение должно будить читатель, а тот ждал " + elapsedMs + " мс");
        } finally {
            read.set(true);
        }
    }

    @Test
    void constructor_whenLgpMissing_closesLgpThenLgfAndPreservesSuppressedErrors() {
        settings.setLgpFileName("missing.lgp");
        settings.setLgpStartPosition(100);

        AtomicReference<LgfReader> lgfRef = new AtomicReference<>();
        AtomicReference<LgpReader> lgpRef = new AtomicReference<>();

        LogFileNotFoundException thrown = assertThrows(LogFileNotFoundException.class, () ->
                new EventLogFileReader(
                        settings,
                        () -> {
                            LgfReader real = new LgfReader(tempDir.resolve("1Cv8.lgf").toString(),
                                    10_000, java.time.Duration.ofHours(1), ParserMetrics.NOOP);
                            LgfReader s = spy(real);
                            lgfRef.set(s);
                            return s;
                        },
                        file -> {
                            LgpReader real = new LgpReader(new LgpReaderConfig(file, ZoneId.systemDefault(),
                                    lgfRef.get(), null, 5, ParserMetrics.NOOP, null, null, null));
                            LgpReader s = spy(real);
                            lgpRef.set(s);
                            return s;
                        }));

        assertNotNull(thrown);
        var order = inOrder(lgpRef.get(), lgfRef.get());
        order.verify(lgpRef.get()).close();
        order.verify(lgfRef.get()).close();
    }

    @Test
    void constructor_whenLgpCloseAlsoThrows_closesLgfAndAttachesSuppressed() {
        settings.setLgpFileName("missing.lgp");
        settings.setLgpStartPosition(100);

        AtomicReference<LgfReader> lgfRef = new AtomicReference<>();
        AtomicReference<LgpReader> lgpRef = new AtomicReference<>();
        RuntimeException closeFailure = new IllegalStateException("close failed");

        LogFileNotFoundException thrown = assertThrows(LogFileNotFoundException.class, () ->
                new EventLogFileReader(
                        settings,
                        () -> {
                            LgfReader s = spy(new LgfReader(tempDir.resolve("1Cv8.lgf").toString(),
                                    10_000, java.time.Duration.ofHours(1), ParserMetrics.NOOP));
                            lgfRef.set(s);
                            return s;
                        },
                        file -> {
                            LgpReader s = spy(new LgpReader(new LgpReaderConfig(file, ZoneId.systemDefault(),
                                    lgfRef.get(), null, 5, ParserMetrics.NOOP, null, null, null)));
                            doThrow(closeFailure).when(s).close();
                            lgpRef.set(s);
                            return s;
                        }));

        verify(lgfRef.get()).close();
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(closeFailure, thrown.getSuppressed()[0]);
    }

    @Test
    void adapterForwardsLgfCacheSettingsToLgfReader() throws Exception {
        com.onec.log.core.EventLogExporterSettings exporterSettings =
                new com.onec.log.core.EventLogExporterSettings();
        exporterSettings.setLogFolder(tempDir.toString());
        exporterSettings.setLoadArchive(true);
        exporterSettings.setLgfCacheMaxSize(42_000);
        exporterSettings.setLgfCacheTtlSec(7_200);

        try (EventLogReaderAdapter adapter = new EventLogReaderAdapter(exporterSettings, null)) {
            var delegateField = EventLogReaderAdapter.class.getDeclaredField("delegate");
            delegateField.setAccessible(true);
            EventLogFileReader fileReader = (EventLogFileReader) delegateField.get(adapter);

            var lgfField = EventLogFileReader.class.getDeclaredField("lgfReader");
            lgfField.setAccessible(true);
            @SuppressWarnings("unchecked")
            AtomicReference<LgfReader> lgfRef = (AtomicReference<LgfReader>) lgfField.get(fileReader);
            LgfReader lgf = lgfRef.get();

            assertNotNull(lgf);
            assertEquals(42_000, lgf.getCacheMaxSize());
            assertEquals(java.time.Duration.ofSeconds(7_200), lgf.getCacheTtl());
        }
    }
}
