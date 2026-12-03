package com.onec.log.core.util;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class UncaughtExceptionLoggingTest {

    private Thread.UncaughtExceptionHandler previousHandler;
    private Logger targetLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        targetLogger = (Logger) LoggerFactory.getLogger(UncaughtExceptionLogging.class);
        appender = new ListAppender<>();
        appender.start();
        targetLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler);
        targetLogger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void defaultHandlerLogsUncaughtExceptionFromPlatformThread() throws Exception {
        UncaughtExceptionLogging.installDefaultHandler();
        RuntimeException failure = new IllegalStateException("platform boom");

        Thread thread = new Thread(() -> {
            throw failure;
        }, "test-platform-boom");
        thread.start();
        thread.join(5_000);

        assertThat(thread.isAlive()).isFalse();
        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).contains("test-platform-boom");
            assertThat(event.getThrowableProxy()).isNotNull();
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo("platform boom");
        });
    }

    @Test
    void defaultHandlerLogsUncaughtErrorFromVirtualThread() throws Exception {
        UncaughtExceptionLogging.installDefaultHandler();
        AssertionError failure = new AssertionError("virtual boom");

        Thread thread = Thread.ofVirtual().name("test-virtual-boom").start(() -> {
            throw failure;
        });
        thread.join(5_000);

        assertThat(thread.isAlive()).isFalse();
        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).contains("test-virtual-boom");
            assertThat(event.getThrowableProxy()).isNotNull();
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(AssertionError.class.getName());
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo("virtual boom");
        });
    }

    @Test
    void loggingFailureFallsBackToStderrWithoutThrowing() {
        org.slf4j.Logger brokenLogger = mock(org.slf4j.Logger.class);
        doThrow(new RuntimeException("appender failed"))
                .when(brokenLogger).error(anyString(), any(), any(Throwable.class));

        Thread.UncaughtExceptionHandler handler = UncaughtExceptionLogging.loggingHandler(brokenLogger);
        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        try {
            System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
            handler.uncaughtException(new Thread("broken-log-thread"), new IllegalArgumentException("original boom"));
        } finally {
            System.setErr(originalErr);
        }

        String stderr = capturedErr.toString(StandardCharsets.UTF_8);
        assertThat(stderr)
                .contains("broken-log-thread")
                .contains("appender failed")
                .contains("original boom");
    }
}
