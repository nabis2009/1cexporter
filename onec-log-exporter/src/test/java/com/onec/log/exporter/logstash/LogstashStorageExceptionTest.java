package com.onec.log.exporter.logstash;

import com.onec.log.core.exception.StorageException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

class LogstashStorageExceptionTest {

    @Test
    void shouldExtendStorageException() {
        LogstashStorageException ex = new LogstashStorageException("test");
        assertInstanceOf(StorageException.class, ex);
    }

    @Test
    void shouldPreserveMessage() {
        LogstashStorageException ex = new LogstashStorageException("error message");
        assertEquals("error message", ex.getMessage());
    }

    @Test
    void shouldPreserveCause() {
        Exception cause = new RuntimeException("root cause");
        LogstashStorageException ex = new LogstashStorageException("error", cause);

        assertEquals("error", ex.getMessage());
        assertSame(cause, ex.getCause());
    }
}
