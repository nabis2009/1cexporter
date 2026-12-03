package com.onec.log.manager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.testkit.CapturedLog;

import java.util.List;

/** Записи лога менеджера; отдельно — об отказах экспортёров, полные и строки повтора. */
final class LogCapture implements AutoCloseable {

    private final CapturedLog log = CapturedLog.of(ExportersManager.class);

    List<ILoggingEvent> events() {
        return log.events();
    }

    List<ILoggingEvent> failureEvents() {
        return events().stream()
                .filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN))
                .filter(e -> e.getFormattedMessage().contains("Failed to execute EventLogExporter")
                        || e.getFormattedMessage().contains("Configuration error for exporter")
                        || e.getFormattedMessage().contains("is still failing"))
                .toList();
    }

    @Override
    public void close() {
        log.close();
    }
}
