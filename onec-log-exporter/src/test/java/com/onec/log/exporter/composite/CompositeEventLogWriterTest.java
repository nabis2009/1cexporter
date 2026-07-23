package com.onec.log.exporter.composite;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogWriter;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("removal") // exercises the deprecated-for-removal CompositeEventLogWriter (removed in the 3.0 sweep)
class CompositeEventLogWriterTest {

    @Test
    void writeEventLogDataAsync_fansOutToAllWriters() throws Exception {
        EventLogWriter writer1 = mock(EventLogWriter.class);
        EventLogWriter writer2 = mock(EventLogWriter.class);
        when(writer1.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(writer2.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));

        try (var composite = new CompositeEventLogWriter(List.of(writer1, writer2))) {
            List<EventLogItem> batch = List.of(mock(EventLogItem.class));

            composite.writeEventLogDataAsync(batch).join();

            verify(writer1).writeEventLogDataAsync(batch);
            verify(writer2).writeEventLogDataAsync(batch);
        }
    }

    @Test
    void readEventLogPositionAsync_returnsMinimumPosition() throws Exception {
        var writer1 = mock(WriterWithPosition.class);
        var writer2 = mock(WriterWithPosition.class);
        when(writer1.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(writer2.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));

        var pos1 = new EventLogPosition("file1.lgp", 100, 50, 10);
        var pos2 = new EventLogPosition("file1.lgp", 200, 100, 5);
        when(writer1.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(pos1));
        when(writer2.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(pos2));

        try (var composite = new CompositeEventLogWriter(List.of(writer1, writer2))) {
            EventLogPosition result = composite.readEventLogPositionAsync().join();

            assertNotNull(result);
            assertEquals(5, result.getId());
        }
    }

    @Test
    void readEventLogPositionAsync_returnsNullWhenAnyPositionIsNull() throws Exception {
        var writer1 = mock(WriterWithPosition.class);
        var writer2 = mock(WriterWithPosition.class);
        when(writer1.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(writer2.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));

        var pos1 = new EventLogPosition("file1.lgp", 100, 50, 10);
        when(writer1.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(pos1));
        when(writer2.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));

        try (var composite = new CompositeEventLogWriter(List.of(writer1, writer2))) {
            EventLogPosition result = composite.readEventLogPositionAsync().join();

            assertNull(result);
        }
    }

    @Test
    void readEventLogPositionAsync_returnsNullWhenNoPositionReaders() throws Exception {
        EventLogWriter writer1 = mock(EventLogWriter.class);

        try (var composite = new CompositeEventLogWriter(List.of(writer1))) {
            EventLogPosition result = composite.readEventLogPositionAsync().join();

            assertNull(result);
        }
    }

    @Test
    void writeEventLogDataAsync_propagatesFirstFailure() throws Exception {
        EventLogWriter writer1 = mock(EventLogWriter.class);
        EventLogWriter writer2 = mock(EventLogWriter.class);
        when(writer1.writeEventLogDataAsync(anyList()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(writer2.writeEventLogDataAsync(anyList()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("write failed")));

        try (var composite = new CompositeEventLogWriter(List.of(writer1, writer2))) {
            var future = composite.writeEventLogDataAsync(List.of(mock(EventLogItem.class)));

            var thrown = assertThrows(CompletionException.class, future::join);
            assertInstanceOf(RuntimeException.class, thrown.getCause());
            assertEquals("write failed", thrown.getCause().getMessage());
            verify(writer1).writeEventLogDataAsync(anyList());
        }
    }

    @Test
    void close_closesAllWriters() throws Exception {
        EventLogWriter writer1 = mock(EventLogWriter.class);
        EventLogWriter writer2 = mock(EventLogWriter.class);

        var composite = new CompositeEventLogWriter(List.of(writer1, writer2));
        composite.close();

        verify(writer1).close();
        verify(writer2).close();
    }

    @Test
    void close_isIdempotent() throws Exception {
        EventLogWriter writer1 = mock(EventLogWriter.class);
        EventLogWriter writer2 = mock(EventLogWriter.class);

        var composite = new CompositeEventLogWriter(List.of(writer1, writer2));
        composite.close();
        composite.close();

        // Моки считают вызовы, а не эффекты: без гарда каждый ребёнок получил бы close() дважды.
        verify(writer1, times(1)).close();
        verify(writer2, times(1)).close();
    }

    @Test
    void close_collectsSuppressedExceptions() throws Exception {
        EventLogWriter writer1 = mock(EventLogWriter.class);
        EventLogWriter writer2 = mock(EventLogWriter.class);
        var ex1 = new RuntimeException("writer1 failed");
        var ex2 = new RuntimeException("writer2 failed");
        when(writer1.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        when(writer2.writeEventLogDataAsync(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        // Use doThrow for void method
        org.mockito.Mockito.doThrow(ex1).when(writer1).close();
        org.mockito.Mockito.doThrow(ex2).when(writer2).close();

        var composite = new CompositeEventLogWriter(List.of(writer1, writer2));
        Exception thrown = assertThrows(RuntimeException.class, composite::close);

        assertEquals("writer1 failed", thrown.getMessage());
        assertEquals(1, thrown.getSuppressed().length);
        assertEquals("writer2 failed", thrown.getSuppressed()[0].getMessage());
    }

    @Test
    void constructor_throwsOnEmptyList() {
        List<EventLogWriter> emptyList = List.of();
        assertThrows(IllegalArgumentException.class, () -> new CompositeEventLogWriter(emptyList));
    }

    @Test
    void constructor_throwsOnNull() {
        assertThrows(NullPointerException.class, () -> new CompositeEventLogWriter(null));
    }

    @Test
    void getWriters_returnsUnmodifiableList() throws Exception {
        EventLogWriter writer1 = mock(EventLogWriter.class);
        try (var composite = new CompositeEventLogWriter(List.of(writer1))) {
            EventLogWriter extraWriter = mock(EventLogWriter.class);
            List<EventLogWriter> writers = composite.getWriters();
            assertThrows(UnsupportedOperationException.class, () -> writers.add(extraWriter));
        }
    }

    interface WriterWithPosition extends EventLogWriter, EventLogPositionReader {}
}
