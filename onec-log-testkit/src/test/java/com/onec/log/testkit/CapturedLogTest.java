package com.onec.log.testkit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("CapturedLog")
class CapturedLogTest {

    /**
     * Запись читается на потоке теста, а MDC и имя потока у неё — пишущего. Аддитивность снята, чтобы
     * запись не зафиксировал консольный аппендер корня: тогда держит только сам захват.
     */
    @Test
    @DisplayName("keeps the MDC and the thread of the writing thread")
    void keepsTheWritingThreadsMdcAndName() throws InterruptedException {
        String name = "test." + CapturedLogTest.class.getName();
        Logger logger = (Logger) LoggerFactory.getLogger(name);
        logger.setAdditive(false);
        try (var log = CapturedLog.of(name)) {
            Thread writer = Thread.ofPlatform().name("capturing-writer").start(() -> {
                MDC.put("databaseName", "TestDB");
                try {
                    logger.info("written with {}", "MDC");
                } finally {
                    MDC.clear();
                }
            });
            writer.join();
            assertNull(MDC.get("databaseName"), "the test thread has no MDC of its own");

            List<ILoggingEvent> events = log.events();
            assertEquals(1, events.size());
            ILoggingEvent event = events.getFirst();
            assertEquals("TestDB", event.getMDCPropertyMap().get("databaseName"));
            assertEquals("capturing-writer", event.getThreadName());
            assertEquals("written with MDC", event.getFormattedMessage());
        } finally {
            logger.setAdditive(true);
        }
    }

    @Test
    @DisplayName("picks the records of one level that start with the given text")
    void picksRecordsByLevelAndMessagePrefix() {
        String name = "test." + CapturedLogTest.class.getName() + ".prefix";
        Logger logger = (Logger) LoggerFactory.getLogger(name);
        try (var log = CapturedLog.of(name)) {
            logger.warn("Lost the watch on {}", "a");
            logger.error("Lost the watch on {}", "b");
            logger.warn("Something else about {}", "c");
            logger.warn("Lost the watch on {}", "d");

            List<String> picked = log.events(Level.WARN, "Lost the watch on ").stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();

            assertEquals(List.of("Lost the watch on a", "Lost the watch on d"), picked);
        }
    }
}
