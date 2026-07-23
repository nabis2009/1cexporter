package com.onec.log.exporter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.composite.CompositeEventLogWriter;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.model.EventLogItem;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

@SuppressWarnings("removal") // constructs the deprecated-for-removal CompositeEventLogWriter to cover the resolver's composite branch (removed in the 3.0 sweep)
class StorageDestinationResolverTest {

    @Test
    void resolveStripsStorageSuffix() {
        EventLogWriter writer = new ClickHouseStorage();
        assertEquals("clickhouse", StorageDestinationResolver.resolve(writer));
    }

    @Test
    void resolveStripsEventLogWriterSuffix() {
        EventLogWriter writer = new CustomEventLogWriter();
        assertEquals("custom", StorageDestinationResolver.resolve(writer));
    }

    @Test
    void resolveUnwrapsFallbackEventLogWriter() {
        EventLogWriter primary = new ClickHouseStorage();
        FallbackEventLogWriter fallback = new FallbackEventLogWriter(
                primary, mock(DiskSpillWriter.class), mock(SpillReplayService.class));

        assertEquals("clickhouse", StorageDestinationResolver.resolve(fallback));
    }

    @Test
    void resolveThrowsOnNull() {
        assertThrows(NullPointerException.class,
                () -> StorageDestinationResolver.resolve((EventLogWriter) null));
    }

    @Test
    void resolveHandlesSimpleClassName() {
        EventLogWriter writer = new LokiStorage();
        assertEquals("loki", StorageDestinationResolver.resolve(writer));
    }

    @Test
    void resolveCompositeWriter() {
        EventLogWriter clickhouse = new ClickHouseStorage();
        EventLogWriter loki = new LokiStorage();
        CompositeEventLogWriter composite = new CompositeEventLogWriter(List.of(clickhouse, loki));
        assertEquals("clickhouse+loki", StorageDestinationResolver.resolve(composite));
    }

    // Test stubs mimicking real storage class names

    private abstract static class StubWriter implements EventLogWriter {
        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {}
    }

    private static class ClickHouseStorage extends StubWriter {}

    private static class CustomEventLogWriter extends StubWriter {}

    private static class LokiStorage extends StubWriter {}
}
