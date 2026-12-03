package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.ConversionInterruptedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Pins the wrapping contract of {@link EventLogExporter#start(AtomicBoolean)}.
 *
 * <p>With an {@link ExportContext} — which is how {@code ExportersManager} always builds the exporter —
 * the session runs inside {@code MdcContextManager.runWithContext} and anything that is not already an
 * {@link EventLogExporterException} or an {@link InterruptedException} is rethrown wrapped. Downstream
 * handlers must therefore unwrap the cause chain; catching a session-level type directly silently never
 * fires. This test exists so that rule is visible from the exporter side too: if {@code start()} is ever
 * changed to rethrow such types unwrapped, this goes red and the manager's unwrapping can be revisited.
 */
@DisplayName("EventLogExporter — обёртывание исключений сессии")
class EventLogExporterWrappingTest {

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
        when(settings.getReadingTimeout()).thenReturn(5);
        when(settings.getRetryAttempts()).thenReturn(1);
        when(settings.getRetryBaseDelayMs()).thenReturn(100L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(1);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(50L);
        when(settings.isLoadArchive()).thenReturn(false);
    }

    @Test
    @Timeout(30)
    @DisplayName("ConversionInterruptedException доезжает наверх завёрнутым, а не своим типом")
    void conversionInterrupted_reachesTheCallerWrapped() {
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        ConversionInterruptedException raised =
                new ConversionInterruptedException("Reference resolution was interrupted", new InterruptedException());
        when(readerFactory.createReader(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenThrow(raised);

        ExportContext context = new ExportContext("exporter-1", "db", null, StorageType.NONE);
        EventLogExporter exporter =
                new EventLogExporter(settings, writer, positionReader, readerFactory, logger, null, context);

        try {
            EventLogExporterException wrapped =
                    assertThrows(EventLogExporterException.class, () -> exporter.start(new AtomicBoolean(false)),
                            "с ExportContext сессия оборачивает всё, кроме EventLogExporterException/InterruptedException");
            assertInstanceOf(ConversionInterruptedException.class, wrapped.getCause(),
                    "исходный тип обязан остаться в cause — по нему его и разворачивает менеджер");
        } finally {
            try {
                exporter.close();
            } catch (Exception _) {
                // best-effort cleanup
            }
        }
        // Thread.interrupted() is deliberately NOT called here: nothing in this path sets the flag.
    }
}
