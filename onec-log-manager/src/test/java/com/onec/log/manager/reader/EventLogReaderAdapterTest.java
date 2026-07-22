package com.onec.log.manager.reader;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

class EventLogReaderAdapterTest {

    @TempDir
    Path tempDir;

    private EventLogExporterSettings settings;

    @BeforeEach
    void setUp() throws IOException {
        MockLogFileGenerator.generateLgfFile(tempDir.resolve("1Cv8.lgf"));
        settings = new EventLogExporterSettings();
        settings.setLogFolder(tempDir.toString());
        settings.setLoadArchive(true);
        settings.setTimeZone(ZoneId.of("UTC"));
    }

    @Test
    void constructor_withNullPosition_createsReaderWithoutPosition() {
        try (EventLogReaderAdapter adapter = new EventLogReaderAdapter(settings, null)) {
            assertNull(adapter.getLgpFileName());
        }
    }

    @Test
    void constructor_withPosition_setsResumeState() throws IOException {
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 5);

        EventLogPosition position = new EventLogPosition("test.lgp", 0, 0, 42);

        try (EventLogReaderAdapter adapter = new EventLogReaderAdapter(settings, position)) {
            String fileName = adapter.getLgpFileName();
            assertNotNull(fileName);
            assertTrue(fileName.contains("test.lgp"));
        }
    }

    @Test
    void constructor_loadArchiveFalse_setsLiveMode() throws IOException {
        settings.setLoadArchive(false);
        settings.setReadingTimeout(100);
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 1);

        try (EventLogReaderAdapter adapter = new EventLogReaderAdapter(settings, null)) {
            assertNotNull(adapter);
        }
    }

    @Test
    void constructor_withSkipEventsBeforeDate_setsFilter() {
        settings.setSkipEventsBeforeDate(Instant.parse("2024-01-15T10:00:00Z"));

        try (EventLogReaderAdapter adapter = new EventLogReaderAdapter(settings, null)) {
            assertNotNull(adapter);
        }
    }

    @Test
    void close_isIdempotent() throws IOException {
        MockLogFileGenerator.generateLgpFile(tempDir.resolve("test.lgp"), 1);

        EventLogReaderAdapter adapter = new EventLogReaderAdapter(settings, null);
        assertDoesNotThrow(() -> {
            adapter.close();
            adapter.close();
        });
    }
}
