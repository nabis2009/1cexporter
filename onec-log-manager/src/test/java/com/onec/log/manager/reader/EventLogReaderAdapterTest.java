package com.onec.log.manager.reader;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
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

    /**
     * Закрепляет конверсию секунд в миллисекунды на границе модуля.
     *
     * <p>Снаружи {@code readingTimeout} задаётся в секундах, а {@link EventLogReaderSettings}
     * работает в миллисекундах. Пока конверсии не было, читатель ждал 1 мс вместо 1 с, и никакой
     * тест этого не ловил: единственной защитой было имя поля. Проверяется нижняя граница —
     * таймаут не может сработать заметно раньше заданной секунды.
     */
    @Test
    void liveMode_readingTimeoutIsInterpretedAsSeconds() throws IOException {
        settings.setLoadArchive(false);
        settings.setReadingTimeout(1);
        MockLogFileGenerator.create()
                .withHeader(true)
                .generate(tempDir.resolve("empty.lgp"));

        try (EventLogReaderAdapter adapter = new EventLogReaderAdapter(settings, null)) {
            CancellationToken token = () -> false;

            long startNanos = System.nanoTime();
            assertThrows(EventLogReaderTimeoutException.class,
                    () -> adapter.readNextEventLogItem(token));
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

            assertTrue(elapsedMs >= 900,
                    "readingTimeout=1 должен означать ~1 секунду ожидания, а ждали " + elapsedMs
                            + " мс — значит секунды снова уехали в поле миллисекунд");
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
