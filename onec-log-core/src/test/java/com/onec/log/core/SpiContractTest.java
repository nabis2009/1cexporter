package com.onec.log.core;

import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("SPI contracts (core interfaces)")
class SpiContractTest {

    @Test
    @DisplayName("EventLogReaderFactory как functional interface принимает settings+position")
    void readerFactoryContract() {
        EventLogPosition pos = new EventLogPosition("test.lgp", 100L, 10L, 1L);
        EventLogExporterSettings settings = new EventLogExporterSettings();

        EventLogReader stubReader = new EventLogReader() {
            @Override
            public com.onec.log.model.EventLogItem readNextEventLogItem(CancellationToken cancellationToken) {
                return null;
            }
            @Override public String getLgpFileName() { return "test.lgp"; }
            @Override public void close() {
                // No-op: this stub reader holds no resources to release.
            }
        };

        EventLogReaderFactory factory = (s, p) -> {
            assertSame(settings, s);
            assertSame(pos, p);
            return stubReader;
        };

        EventLogReader result = factory.createReader(settings, pos);
        assertSame(stubReader, result);
    }

    @Test
    @DisplayName("EventLogReaderFactory принимает null position (fresh start)")
    void readerFactoryAcceptsNullPosition() {
        EventLogReaderFactory factory = (s, p) -> {
            assertNull(p);
            return null;
        };
        assertNull(factory.createReader(new EventLogExporterSettings(), null));
    }

    @Test
    @DisplayName("EventLogPositionReader возвращает CompletableFuture с сохранённой позицией")
    void positionReaderContract() throws Exception {
        EventLogPosition stored = new EventLogPosition("log.lgp", 500L, 50L, 42L);
        EventLogPositionReader reader = () -> CompletableFuture.completedFuture(stored);

        EventLogPosition result = reader.readEventLogPositionAsync().get();

        assertEquals("log.lgp", result.getFileName());
        assertEquals(500L, result.getEndPosition());
        assertEquals(42L, result.getId());
    }

    @Test
    @DisplayName("EventLogPositionReader может вернуть future с null при первом запуске")
    void positionReaderFirstRun() throws Exception {
        EventLogPositionReader reader = () -> CompletableFuture.completedFuture(null);
        assertNull(reader.readEventLogPositionAsync().get());
    }

    @Test
    @DisplayName("EventLogPositionReader: future, завершившееся с ошибкой, пробрасывается как ExecutionException")
    void positionReaderErrorPropagation() {
        EventLogPositionReader reader = () ->
                CompletableFuture.failedFuture(new RuntimeException("boom"));

        java.util.concurrent.ExecutionException ex = assertThrows(
                java.util.concurrent.ExecutionException.class,
                () -> reader.readEventLogPositionAsync().get());
        assertEquals("boom", ex.getCause().getMessage());
    }
}
