package com.onec.log.manager.reader;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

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
}
