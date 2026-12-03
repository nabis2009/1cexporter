package com.onec.log.testkit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Записи логгера и его потомков, пока захват не закрыт.
 *
 * <p>В журнал пишут потоки, которых тест не ждёт, а {@code doAppend} синхронизирован на аппендере.
 * Поэтому {@link #events()} копирует записи под тем же монитором: без него список может поменяться
 * под копией.
 *
 * <p>MDC, имя потока и текст записи Logback берёт лениво — с того потока, который первым спросит.
 * Захват фиксирует их на пишущем потоке, иначе тест прочёл бы свои — MDC теста вместо MDC потока
 * экспортёра, — если запись не зафиксировал другой аппендер, например консольный у корня.
 */
public final class CapturedLog implements AutoCloseable {

    private final Logger logger;
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>() {
        @Override
        protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            super.append(event);
        }
    };

    private CapturedLog(Logger logger) {
        this.logger = logger;
        appender.start();
        logger.addAppender(appender);
    }

    /**
     * Начинает захват записей логгера класса.
     *
     * @param owner класс, по которому назван логгер
     * @return захват; закрыть, когда записи больше не нужны
     */
    public static CapturedLog of(Class<?> owner) {
        return new CapturedLog((Logger) LoggerFactory.getLogger(owner));
    }

    /**
     * Начинает захват записей логгера и всех его потомков, например целой библиотеки по имени пакета.
     *
     * @param loggerName имя логгера
     * @return захват; закрыть, когда записи больше не нужны
     */
    public static CapturedLog of(String loggerName) {
        return new CapturedLog((Logger) LoggerFactory.getLogger(loggerName));
    }

    /**
     * Снимок записей на сейчас.
     *
     * @return записи в порядке поступления
     */
    public List<ILoggingEvent> events() {
        synchronized (appender) {
            return List.copyOf(appender.list);
        }
    }

    /**
     * Снимок записей одного уровня на сейчас.
     *
     * @param level уровень записей
     * @return записи этого уровня в порядке поступления
     */
    public List<ILoggingEvent> events(Level level) {
        return events().stream()
                .filter(e -> e.getLevel() == level)
                .toList();
    }

    /**
     * Снимок записей одного уровня, текст которых начинается с заданного, на сейчас.
     *
     * @param level         уровень записей
     * @param messagePrefix начало отформатированного текста записи
     * @return такие записи в порядке поступления
     */
    public List<ILoggingEvent> events(Level level, String messagePrefix) {
        return events(level).stream()
                .filter(e -> e.getFormattedMessage().startsWith(messagePrefix))
                .toList();
    }

    /**
     * Отформатированные тексты записей в том же порядке.
     *
     * @param events снимок записей
     * @return список текстов записей
     */
    public static List<String> messages(List<ILoggingEvent> events) {
        return events.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
    }
}
