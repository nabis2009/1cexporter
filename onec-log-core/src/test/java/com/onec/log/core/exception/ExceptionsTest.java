package com.onec.log.core.exception;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ExceptionsTest {

    @Test
    void testOnecLogException() {
        OnecLogException ex = new OnecLogException("message");
        assertThat(ex.getMessage()).isEqualTo("message");

        Exception cause = new Exception("cause");
        OnecLogException exWithCause = new OnecLogException("message", cause);
        assertThat(exWithCause.getMessage()).isEqualTo("message");
        assertThat(exWithCause.getCause()).isEqualTo(cause);
    }

    @Test
    void testConfigurationException() {
        ConfigurationException ex = new ConfigurationException("message");
        assertThat(ex.getMessage()).isEqualTo("message");
    }

    @Test
    void testLogParseException() {
        LogParseException ex = new LogParseException("message");
        assertThat(ex.getMessage()).isEqualTo("message");
    }

    @Test
    void testStorageException() {
        StorageException ex = new StorageException("message");
        assertThat(ex.getMessage()).isEqualTo("message");
    }

    @Test
    void testLogFileNotFoundException() {
        LogFileNotFoundException ex = new LogFileNotFoundException("message");
        assertThat(ex.getMessage()).isEqualTo("message");
    }

    @Test
    void testStorageTimeoutException() {
        StorageTimeoutException ex = new StorageTimeoutException("timed out");
        assertThat(ex.getMessage()).isEqualTo("timed out");
        assertThat(ex).isInstanceOf(StorageException.class);

        Exception cause = new Exception("timeout cause");
        StorageTimeoutException exWithCause = new StorageTimeoutException("timed out", cause);
        assertThat(exWithCause.getMessage()).isEqualTo("timed out");
        assertThat(exWithCause.getCause()).isEqualTo(cause);
    }

    @Test
    void testEventLogReaderTimeoutException() {
        EventLogReaderTimeoutException ex = new EventLogReaderTimeoutException("message");
        assertThat(ex.getMessage()).isEqualTo("message");
        assertThat(ex).isInstanceOf(OnecLogException.class);

        Exception cause = new Exception("cause");
        EventLogReaderTimeoutException exWithCause = new EventLogReaderTimeoutException("message", cause);
        assertThat(exWithCause.getMessage()).isEqualTo("message");
        assertThat(exWithCause.getCause()).isEqualTo(cause);
    }
}
