package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("EventLogExporter — timeout в initializeReader")
class EventLogExporterReaderTimeoutTest {

    @TempDir
    Path tempDir;

    private EventLogExporterSettings settings;
    private EventLogWriter writer;
    private EventLogPositionReader positionReader;
    private EventLogReaderFactory readerFactory;
    private Logger logger;

    @BeforeEach
    void setUp() {
        settings = mock(EventLogExporterSettings.class);
        writer = mock(EventLogWriter.class);
        positionReader = mock(EventLogPositionReader.class);
        readerFactory = mock(EventLogReaderFactory.class);
        logger = mock(Logger.class);

        when(settings.getLogFolder()).thenReturn(tempDir.toString());
        when(settings.getPortion()).thenReturn(10);
        when(settings.getWritingMaxDop()).thenReturn(1);
        when(settings.getCollectedFactor()).thenReturn(2);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(1);
        when(settings.getRetryBaseDelayMs()).thenReturn(100L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(1);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(50L);
        when(settings.isLoadArchive()).thenReturn(false);
    }

    @Test
    @Timeout(10)
    @DisplayName("initializeReader не должен зависать при подвисшем positionReader")
    void shouldFailFastOnHangingPositionReader() {
        // Вечно зависший future имитирует подвисший DB-запрос/сетевой запрос.
        when(positionReader.readEventLogPositionAsync()).thenReturn(new CompletableFuture<>());

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);
        AtomicBoolean cancel = new AtomicBoolean(false);

        long start = System.nanoTime();
        ExportConnectionException ex;
        try {
            ex = assertThrows(ExportConnectionException.class, () -> exporter.start(cancel));
        } finally {
            try {
                exporter.close();
            } catch (Exception _) {
                // best-effort cleanup
            }
        }
        long elapsedSec = (System.nanoTime() - start) / 1_000_000_000L;

        assertTrue(elapsedSec <= 5,
                "initializeReader должен упасть по таймауту за ~ReadingTimeout секунд, а не зависнуть");
        assertTrue(ex.getMessage().toLowerCase().contains("timed out"),
                "Сообщение должно указывать на таймаут, получено: " + ex.getMessage());
    }
}
