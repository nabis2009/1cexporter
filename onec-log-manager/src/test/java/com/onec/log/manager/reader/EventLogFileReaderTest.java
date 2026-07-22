package com.onec.log.manager.reader;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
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
        settings.setReadingTimeout(100);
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
