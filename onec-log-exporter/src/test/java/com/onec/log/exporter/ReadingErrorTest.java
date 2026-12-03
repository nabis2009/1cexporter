package com.onec.log.exporter;

import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.core.exception.ReferenceResolutionException;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * An {@link Error} from reading the log fails the session, and the event it broke on stays before the
 * cursor: the next session reads it again (ADR-0013). Since #140 the converter's {@code Error} takes
 * this path too.
 *
 * <p>Nothing in the exporter catches it: the {@code finally} of the session closes the pipeline the
 * ordinary way, the writer drains what was read before the {@code Error}, and {@code start()} throws the
 * {@code Error} itself — the manager records it as the session's failure. Green on develop too: the path
 * is not new, but no test covered a throw from the read inside the loop.
 *
 * <p>Any other exception from the read takes the same path, except that {@code start()} wraps it in an
 * {@link EventLogExporterException}; the manager records the wrapper, and the failure screen shows the
 * deepest cause. Since #147 a failure to resolve the event's references takes this path too.
 */
class ReadingErrorTest extends AbstractSessionDeathTest {

    private static final int FAILING_READ = 8;

    @Test
    @Timeout(30)
    @DisplayName("An Error from the read fails the session; what came before is written, the cursor stops short of it")
    void errorFromTheReadFailsTheSessionAndKeepsTheEventBeforeTheCursor() throws Exception {
        var linkage = new NoClassDefFoundError(LINKAGE);
        failOnRead(linkage);
        var storage = new RecordingStorage();
        var exporter = exporterOver(storage);

        Error thrown;
        try {
            thrown = assertThrows(Error.class, () -> exporter.start(new AtomicBoolean(false)));
        } finally {
            exporter.close();
        }

        assertSame(linkage, thrown, "the Error itself, not a wrapper");
        assertTheEventStaysBeforeTheCursor(storage);
    }

    @Test
    @Timeout(30)
    @DisplayName("An exception from the read fails the session the same way, wrapped in EventLogExporterException")
    void exceptionFromTheReadFailsTheSessionAndKeepsTheEventBeforeTheCursor() throws Exception {
        var broken = new ReferenceResolutionException("00000001.lgp", FAILING_READ * 10L,
                new LogParseException("Failed to read next node from LGF file: 1Cv8.lgf"));
        failOnRead(broken);
        var storage = new RecordingStorage();
        var exporter = exporterOver(storage);

        EventLogExporterException thrown;
        try {
            thrown = assertThrows(EventLogExporterException.class, () -> exporter.start(new AtomicBoolean(false)));
        } finally {
            exporter.close();
        }

        assertSame(broken, thrown.getCause(), "the exception itself is the cause the manager records");
        assertTheEventStaysBeforeTheCursor(storage);
    }

    /** The {@value #FAILING_READ}th read throws {@code failure}; every other one returns the next event. */
    private void failOnRead(Throwable failure) {
        // doAnswer, not when(): stubbing through a call would run the bench's answer once and shift the count.
        doAnswer(_ -> {
            int n = readCount.incrementAndGet();
            if (n == FAILING_READ) {
                throw failure;
            }
            return item(n);
        }).when(reader).readNextEventLogItem(any());
    }

    private EventLogExporter exporterOver(RecordingStorage storage) {
        var context = new ExportContext("exp-read", "TestDB", "00000001.lgp", StorageType.LOKI);
        return new EventLogExporter(settings, storage, storage, readerFactory, logger, metrics, context);
    }

    private void assertTheEventStaysBeforeTheCursor(RecordingStorage storage) {
        assertEquals(FAILING_READ, readCount.get(), "nothing is read past the failure");
        assertEquals(LongStream.range(1, FAILING_READ).boxed().toList(), storage.writtenIds(),
                "everything read before the failure is written");
        assertEquals(FAILING_READ - 1L, storage.saved.get().getId(),
                "the cursor stands right before the event the read broke on");
        assertEquals(0L, counterTotal("onec.log.events.lost"));
        assertEquals(0L, counterTotal("onec.log.events.discarded"), "nothing read is left undelivered");
    }

    /** Storage that accepts every batch and keeps the cursor in memory. */
    private static final class RecordingStorage
            implements EventLogWriter, EventLogPositionReader, EventLogPositionWriter {

        private final List<EventLogItem> written = new CopyOnWriteArrayList<>();
        private final AtomicReference<EventLogPosition> saved = new AtomicReference<>();

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            written.addAll(entities);
            return CompletableFuture.completedFuture(null);
        }

        List<Long> writtenIds() {
            return written.stream().map(EventLogItem::getId).sorted().toList();
        }

        @Override
        public CompletableFuture<Void> saveEventLogPositionAsync(EventLogPosition position) {
            saved.set(position);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<EventLogPosition> readEventLogPositionAsync() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}
