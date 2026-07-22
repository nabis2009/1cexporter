package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;

import java.io.File;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CheckpointTest {

    private EventLogExporterSettings settings;
    @Mock
    private EventLogWriter writer;
    @Mock
    private EventLogPositionReader positionReader;
    @Mock
    private EventLogReader reader;
    @Mock
    private EventLogReaderFactory readerFactory;
    @Mock
    private Logger logger;

    @TempDir
    File tempLogDir;

    private EventLogExporter exporter;

    @BeforeEach
    void setUp() {
        settings = new EventLogExporterSettings();
        settings.setLogFolder(tempLogDir.getAbsolutePath());
        settings.setWritingMaxDop(1);
        settings.setCollectedFactor(1);
        settings.setPortion(10);
        settings.setReadingTimeout(1);
    }

    @Test
    void testResumeFromCheckpoint() throws Exception {
        // Arrange
        EventLogPosition savedPosition = new EventLogPosition("file.lgp", 1000L, 1000L, 123L);
        settings.setLoadArchive(false);
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(savedPosition));
        when(readerFactory.createReader(settings, savedPosition)).thenReturn(reader);

        exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);

        // Act
        AtomicBoolean token = new AtomicBoolean(true);
        exporter.start(token);

        // Assert
        verify(positionReader).readEventLogPositionAsync();
        verify(readerFactory).createReader(settings, savedPosition);
    }

    @Test
    void testStartFromScratchWhenNoCheckpoint() throws Exception {
        // Arrange
        settings.setLoadArchive(false);
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(settings, null)).thenReturn(reader);

        exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);

        AtomicBoolean token = new AtomicBoolean(true);
        exporter.start(token);

        // Assert
        verify(positionReader).readEventLogPositionAsync();
        verify(readerFactory).createReader(settings, null);
    }

    @Test
    void testSkipCheckpointInArchiveMode() throws Exception {
        // Arrange
        settings.setLoadArchive(true);
        when(readerFactory.createReader(settings, null)).thenReturn(reader);

        exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);

        AtomicBoolean token = new AtomicBoolean(true);
        exporter.start(token);

        // Assert
        verify(positionReader, never()).readEventLogPositionAsync();
        verify(readerFactory).createReader(settings, null);
    }
}
